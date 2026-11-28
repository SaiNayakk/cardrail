package app.cardrail.gateway;

import app.cardrail.common.ApiException;
import app.cardrail.gateway.Merchants.Merchant;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Hosted card-form checkout sessions: lets merchants such as Sprout send customers to Railpay's hosted checkout page
 * (which embeds the vault card form and issuer step-up) and return cleanly with a linked {@code pay_...} id.
 */
@Service
public class CheckoutSessions {

    static final Duration SESSION_TTL = Duration.ofMinutes(30);

    public record FxQuote(
            long transactionAmount,
            String transactionCurrency,
            long billingAmount,
            String billingCurrency,
            String conversionRate,
            BigDecimal baseInrPerUsd,
            Integer markupBps) {}

    public record View(
            String id,
            String object,
            String status,
            long amount,
            String currency,
            long billingAmount,
            String billingCurrency,
            String conversionRate,
            String description,
            String clientReferenceId,
            String url,
            String returnUrl,
            String cancelUrl,
            String payment,
            String paymentStatus,
            Instant createdAt,
            Instant expiresAt) {}

    public record PublicState(
            String id,
            String status,
            String merchantName,
            String publishableKey,
            long amount,
            String currency,
            long billingAmount,
            String billingCurrency,
            String conversionRate,
            String description,
            String returnUrl,
            String cancelUrl,
            String payment,
            String paymentStatus,
            String declineReason,
            String challengePath,
            Instant expiresAt) {}

    private record Row(
            String id,
            String merchantId,
            long amountCents,
            String currency,
            Long billingAmountCents,
            String billingCurrency,
            String conversionRate,
            String description,
            String clientReferenceId,
            String returnUrl,
            String cancelUrl,
            String paymentId,
            String status,
            Instant createdAt,
            Instant expiresAt) {}

    private static final String SELECT = """
            select id, merchant_id, amount_cents, currency, billing_amount_cents, billing_currency, conversion_rate,
                   description, client_reference_id, return_url, cancel_url, payment_id, status, created_at, expires_at
            from checkout_sessions""";

    private final JdbcClient jdbc;
    private final Clients clients;
    private final Merchants merchants;
    private final Payments payments;
    private final TransactionTemplate tx;
    private final Clock clock;

    public CheckoutSessions(JdbcClient jdbc, Clients clients, Merchants merchants, Payments payments,
                            TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.merchants = merchants;
        this.payments = payments;
        this.tx = tx;
        this.clock = clock;
    }

    public FxQuote quote(String currency, long amountMinorUnits) {
        String upper = currency == null ? "INR" : currency.toUpperCase();
        if (!"INR".equals(upper) && !"USD".equals(upper)) {
            throw ApiException.invalid("unsupported_currency", "Railpay supports usd or inr quotes only");
        }
        if (amountMinorUnits <= 0) {
            throw ApiException.invalid("invalid_amount", "amount must be positive");
        }
        if ("USD".equals(upper)) {
            return new FxQuote(amountMinorUnits, "usd", amountMinorUnits, "usd", null, null, 0);
        }
        try {
            var q = clients.directory().get()
                    .uri("/v1/fx/quote?currency={c}&amount={a}", "INR", amountMinorUnits)
                    .retrieve().body(FxQuote.class);
            if (q == null) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "fx_unavailable", "FX rate service returned no quote");
            }
            return new FxQuote(q.transactionAmount(), "inr", q.billingAmount(), "usd", q.conversionRate(),
                    q.baseInrPerUsd(), q.markupBps());
        } catch (RestClientException e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "fx_unavailable",
                    "FX rate service unavailable; try again shortly");
        }
    }

    public View create(Merchant merchant, long amountMinorUnits, String currency, String description,
                       String clientReferenceId, String returnUrl, String cancelUrl) {
        String merchantCurrency = merchant.currency() == null ? "USD" : merchant.currency().toUpperCase();
        String upper = currency == null ? "" : currency.toUpperCase();
        if ((!"USD".equals(upper) && !"INR".equals(upper)) || !upper.equals(merchantCurrency)) {
            throw ApiException.invalid("unsupported_currency",
                    "Railpay takes payments in " + merchantCurrency.toLowerCase() + " for this merchant");
        }
        validateUrl(returnUrl, "returnUrl");
        if (cancelUrl != null && !cancelUrl.isBlank()) {
            validateUrl(cancelUrl, "cancelUrl");
        }
        FxQuote q = quote(upper, amountMinorUnits);
        String id = Keys.random("cs_", 20);
        Instant now = clock.instant();
        Instant expiresAt = now.plus(SESSION_TTL);
        jdbc.sql("""
                insert into checkout_sessions (id, merchant_id, amount_cents, currency, billing_amount_cents,
                                               billing_currency, conversion_rate, description, client_reference_id,
                                               return_url, cancel_url, status, created_at, expires_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?)""")
                .params(id, merchant.id(), amountMinorUnits, upper, q.billingAmount(), q.billingCurrency().toUpperCase(),
                        q.conversionRate(), description, clientReferenceId, returnUrl, cancelUrl,
                        java.sql.Timestamp.from(now), java.sql.Timestamp.from(expiresAt))
                .update();
        return getForMerchant(merchant.id(), id);
    }

    public View getForMerchant(String merchantId, String id) {
        Row row = jdbc.sql(SELECT + " where merchant_id = ? and id = ?").params(merchantId, id).query(Row.class)
                .optional().orElseThrow(() -> ApiException.notFound("checkout session " + id));
        String paymentStatus = row.paymentId() == null ? null : payments.byId(merchantId, row.paymentId())
                .map(p -> p.status().toLowerCase()).orElse(null);
        String effectiveStatus = effectiveStatus(row);
        return new View(row.id(), "checkout_session", effectiveStatus, row.amountCents(), row.currency().toLowerCase(),
                row.billingAmountCents() != null ? row.billingAmountCents() : row.amountCents(),
                row.billingCurrency() != null ? row.billingCurrency().toLowerCase() : row.currency().toLowerCase(),
                row.conversionRate(), row.description(), row.clientReferenceId(),
                "/hosted/checkout/" + row.id(), row.returnUrl(), row.cancelUrl(),
                row.paymentId(), paymentStatus, row.createdAt(), row.expiresAt());
    }

    public PublicState getPublic(String id) {
        Row row = jdbc.sql(SELECT + " where id = ?").param(id).query(Row.class)
                .optional().orElseThrow(() -> ApiException.notFound("checkout session " + id));
        Merchant m = merchants.byId(row.merchantId()).orElseThrow();
        Payments.Payment p = row.paymentId() == null ? null : payments.byId(m.id(), row.paymentId()).orElse(null);
        String challengePath = p == null ? null : payments.challengePath(p.id()).orElse(null);
        return new PublicState(row.id(), effectiveStatus(row), m.name(), m.publishableKey(), row.amountCents(),
                row.currency().toLowerCase(),
                row.billingAmountCents() != null ? row.billingAmountCents() : row.amountCents(),
                row.billingCurrency() != null ? row.billingCurrency().toLowerCase() : row.currency().toLowerCase(),
                row.conversionRate(), row.description(), row.returnUrl(), row.cancelUrl(),
                row.paymentId(), p == null ? null : p.status().toLowerCase(),
                p == null ? null : p.declineReason(), challengePath, row.expiresAt());
    }

    public PublicState pay(String sessionId, String token) {
        Row row = tx.execute(s -> {
            Row r = jdbc.sql(SELECT + " where id = ? for update").param(sessionId).query(Row.class)
                    .optional().orElseThrow(() -> ApiException.notFound("checkout session " + sessionId));
            if ("EXPIRED".equals(r.status()) || (r.expiresAt().isBefore(clock.instant()) && "OPEN".equals(r.status()))) {
                jdbc.sql("update checkout_sessions set status = 'EXPIRED' where id = ?").param(sessionId).update();
                throw new ApiException(HttpStatus.GONE, "session_expired", "this checkout session has expired");
            }
            if ("COMPLETE".equals(r.status())) {
                throw new ApiException(HttpStatus.CONFLICT, "already_completed", "this checkout session is already complete");
            }
            return r;
        });
        Merchant merchant = merchants.byId(row.merchantId()).orElseThrow();
        Payments.Payment payment = payments.authorise(merchant, row.amountCents(), row.currency().toLowerCase(),
                token, row.description(), true, true, sessionId);
        String sessionStatus = ("CAPTURED".equals(payment.status()) || "AUTHORISED".equals(payment.status())
                || "UNKNOWN".equals(payment.status())) ? "COMPLETE" : "OPEN";
        jdbc.sql("update checkout_sessions set payment_id = ?, status = ? where id = ?")
                .params(payment.id(), sessionStatus, sessionId).update();
        return getPublic(sessionId);
    }

    public PublicState confirm(String sessionId) {
        Row row = jdbc.sql(SELECT + " where id = ?").param(sessionId).query(Row.class)
                .optional().orElseThrow(() -> ApiException.notFound("checkout session " + sessionId));
        if (row.paymentId() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "no_payment", "no payment started for this checkout session yet");
        }
        Merchant merchant = merchants.byId(row.merchantId()).orElseThrow();
        Payments.Payment payment = payments.confirm(merchant, row.paymentId());
        if ("CAPTURED".equals(payment.status()) || "AUTHORISED".equals(payment.status()) || "UNKNOWN".equals(payment.status())) {
            jdbc.sql("update checkout_sessions set status = 'COMPLETE' where id = ?").param(sessionId).update();
        }
        return getPublic(sessionId);
    }

    private String effectiveStatus(Row row) {
        if ("OPEN".equals(row.status()) && row.expiresAt().isBefore(clock.instant())) {
            return "expired";
        }
        return row.status().toLowerCase();
    }

    private static void validateUrl(String url, String field) {
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://") || url.startsWith("/"))) {
            throw ApiException.invalid("invalid_" + field, field + " must be an http(s) URL or relative path");
        }
    }
}
