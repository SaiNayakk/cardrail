package app.cardrail.closedloop;

import app.cardrail.common.ApiException;
import app.cardrail.common.CommonWeb;
import app.cardrail.common.clearing.ClearingFile;
import app.cardrail.common.clearing.ClearingFile.Record;
import app.cardrail.common.clearing.ClearingFile.Type;
import app.cardrail.common.ledger.Ledger;
import app.cardrail.common.trace.TraceReporter;
import app.cardrail.iso8583.ConversionRate;
import app.cardrail.iso8583.IsoMessage;
import app.cardrail.iso8583.Luhn;
import app.cardrail.iso8583.Subelements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static app.cardrail.iso8583.ResponseCode.*;

/**
 * Meridian, a closed loop: the cardmember's bank, the merchant's bank and the network are one company.
 *
 * <p>Supports USD merchants directly and cross-border INR merchants by converting INR transaction amounts into USD
 * cardmember billing amounts and settling merchants in their own currency.
 */
@Service
public class Meridian {

    private static final Logger log = LoggerFactory.getLogger(Meridian.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final String USD = "840";
    private static final String INR = "356";
    static final String PARTY = "meridian";
    static final String BANK = "bank:operating";

    public record Card(UUID id, UUID accountId, String last4, String expiry, String status) {}

    public record Issued(UUID accountId, UUID cardId, String pan, String expiry, String cid) {}

    private final MeridianApplication.Properties props;
    private final JdbcClient jdbc;
    private final MeridianKeys keys;
    private final Ledger ledger;
    private final TransactionTemplate tx;
    private final TraceReporter trace;
    private final Clock clock;
    private final RestClient gateway;
    private final BigDecimal inrPerUsd;
    private final String inrToUsdRateField10;

    public Meridian(MeridianApplication.Properties props, JdbcClient jdbc, MeridianKeys keys, TransactionTemplate tx, TraceReporter trace,
                    Clock clock) {
        this.props = props;
        this.jdbc = jdbc;
        this.keys = keys;
        this.ledger = new Ledger(jdbc);
        this.tx = tx;
        this.trace = trace;
        this.clock = clock;
        this.gateway = CommonWeb.internalClient(props.gatewayUrl(), props.internalKey(), Duration.ofSeconds(5));
        MeridianApplication.Properties.Fx fx = props.effectiveFx();
        this.inrPerUsd = fx.inrPerUsd();
        BigDecimal factor = BigDecimal.ONE.add(BigDecimal.valueOf(fx.markupBps()).divide(BigDecimal.valueOf(10_000), 8, RoundingMode.HALF_UP));
        this.inrToUsdRateField10 = ConversionRate.encode(factor.divide(inrPerUsd, 10, RoundingMode.HALF_UP));
    }

    public Ledger ledger() {
        return ledger;
    }

    // ---- cards

    public Issued open(String name, long limitCents, String fourteen, String expiry, String label) {
        String pan = fourteen + Luhn.checkDigit(fourteen);
        UUID account = UUID.randomUUID();
        UUID card = UUID.randomUUID();
        tx.executeWithoutResult(s -> {
            jdbc.sql("insert into accounts (id, name, limit_cents) values (?, ?, ?)").params(account, name, limitCents).update();
            jdbc.sql("""
                    insert into cards (id, account_id, pan_hash, pan_encrypted, last4, expiry, status, label)
                    values (?, ?, ?, ?, ?, ?, 'ACTIVE', ?)""")
                    .params(card, account, keys.panHash(pan), keys.encrypt(pan), pan.substring(pan.length() - 4), expiry, label).update();
        });
        return new Issued(account, card, pan, expiry, keys.cid(pan, expiry));
    }

    public Optional<Card> card(String pan) {
        return jdbc.sql("select id, account_id, last4, expiry, status from cards where pan_hash = ?").param(keys.panHash(pan))
                .query(Card.class).optional();
    }

    // ---- authorisation: Meridian as the issuer, reached without a network

    public IsoMessage authorise(IsoMessage request) {
        for (int field : new int[] {2, 3, 4, 11, 14, 32, 37, 49}) {
            if (!request.has(field)) {
                return request.response(FORMAT_ERROR);
            }
        }
        String txCurrency = request.get(49);
        if (!USD.equals(txCurrency) && !INR.equals(txCurrency)) {
            return request.response(INVALID_TRANSACTION);
        }
        long txAmount = Long.parseLong(request.get(4));
        if (txAmount <= 0) {
            return request.response(INVALID_AMOUNT);
        }
        String rate = INR.equals(txCurrency) ? inrToUsdRateField10 : null;
        long billingAmount = INR.equals(txCurrency) ? ConversionRate.convert(txAmount, rate) : txAmount;
        IsoMessage enriched = copy(request);
        if (rate != null) {
            enriched.set(6, String.format("%012d", billingAmount))
                    .set(10, rate)
                    .set(51, USD);
        }

        var seen = answer(request.get(32), request.get(37));
        if (seen.isPresent()) {
            return respond(enriched, seen.get());
        }
        boolean refund = request.get(3).startsWith("20");
        UUID merchant = merchant(request.get(32), request.get(42),
                request.has(43) ? request.get(43).substring(0, 25).trim() : request.get(42),
                INR.equals(txCurrency) ? "INR" : "USD");
        String pan = request.get(2);
        Optional<Card> found = card(pan);
        if (found.isEmpty()) {
            return record(enriched, null, merchant, refund, billingAmount, txAmount, txCurrency, rate, INVALID_CARD);
        }
        Card card = found.get();
        if (refund) {
            return record(enriched, card, merchant, true, billingAmount, txAmount, txCurrency, rate, APPROVED);
        }
        if (!"ACTIVE".equals(card.status())) {
            return record(enriched, card, merchant, false, billingAmount, txAmount, txCurrency, rate,
                    "LOST".equals(card.status()) ? LOST_CARD : RESTRICTED_CARD);
        }
        YearMonth expires = YearMonth.of(2000 + Integer.parseInt(card.expiry().substring(0, 2)), Integer.parseInt(card.expiry().substring(2)));
        if (!card.expiry().equals(request.get(14)) || YearMonth.now(clock.withZone(ZoneOffset.UTC)).isAfter(expires)) {
            return record(enriched, card, merchant, false, billingAmount, txAmount, txCurrency, rate, EXPIRED_CARD);
        }
        if (request.has(48)) {
            String cid = Subelements.decode(request.get(48)).get(Subelements.CVV2);
            if (cid != null && !MessageDigest.isEqual(cid.getBytes(), keys.cid(pan, card.expiry()).getBytes())) {
                return record(enriched, card, merchant, false, billingAmount, txAmount, txCurrency, rate, CVV2_MISMATCH);
            }
        }
        return tx.execute(s -> {
            record Account(long balanceCents, long limitCents) {}
            Account a = jdbc.sql("select balance_cents, limit_cents from accounts where id = ? for update").param(card.accountId())
                    .query(Account.class).single();
            long held = jdbc.sql("select coalesce(sum(hold_cents), 0) from authorisations where account_id = ? and status = 'APPROVED'")
                    .param(card.accountId()).query(Long.class).single();
            return record(enriched, card, merchant, false, billingAmount, txAmount, txCurrency, rate,
                    a.balanceCents() + held + billingAmount > a.limitCents() ? INSUFFICIENT_FUNDS : APPROVED);
        });
    }

    private IsoMessage record(IsoMessage request, Card card, UUID merchant, boolean refund, long billingAmount,
                              long txAmount, String txCurrency, String conversionRate, String code) {
        boolean approved = APPROVED.equals(code);
        jdbc.sql("""
                insert into authorisations (id, card_id, account_id, merchant_id, acquirer_id, rrn, kind, amount_cents,
                                            tx_amount_cents, tx_currency, conversion_rate, response_code, auth_code, status, hold_cents)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) on conflict (acquirer_id, rrn) do nothing""")
                .params(UUID.randomUUID(), card == null ? null : card.id(), card == null ? null : card.accountId(),
                        merchant, request.get(32), request.get(37), refund ? "REFUND" : "PURCHASE", billingAmount,
                        txAmount, txCurrency, conversionRate, code, approved ? authCode() : null,
                        approved ? "APPROVED" : "DECLINED", approved && !refund ? billingAmount : 0)
                .update();
        return answer(request.get(32), request.get(37)).map(r -> respond(request, r)).orElseThrow();
    }

    /** A reversal: the hold goes, whatever the original's fate. A reversal of something never seen is remembered. */
    public IsoMessage reverse(IsoMessage reversal) {
        int changed = jdbc.sql("update authorisations set status = 'REVERSED', hold_cents = 0 where acquirer_id = ? and rrn = ? and status = 'APPROVED'")
                .params(reversal.get(32), reversal.get(37)).update();
        if (changed == 0) {
            jdbc.sql("""
                    insert into authorisations (id, acquirer_id, rrn, amount_cents, response_code, status)
                    values (?, ?, ?, 0, '25', 'REVERSED') on conflict (acquirer_id, rrn) do nothing""")
                    .params(UUID.randomUUID(), reversal.get(32), reversal.get(37)).update();
        }
        return reversal.response(APPROVED);
    }

    private Optional<IsoMessage> answer(String acquirerId, String rrn) {
        record Row(String responseCode, String authCode) {}
        return jdbc.sql("select response_code, auth_code from authorisations where acquirer_id = ? and rrn = ?").params(acquirerId, rrn)
                .query(Row.class).optional().map(r -> {
                    IsoMessage m = new IsoMessage("0110").set(39, r.responseCode());
                    if (r.authCode() != null) {
                        m.set(38, r.authCode());
                    }
                    return m;
                });
    }

    private static IsoMessage respond(IsoMessage request, IsoMessage decided) {
        IsoMessage response = request.response(decided.get(39));
        if (decided.has(38)) {
            response.set(38, decided.get(38));
        }
        return response;
    }

    private static IsoMessage copy(IsoMessage message) {
        IsoMessage copy = new IsoMessage(message.mti());
        message.fields().forEach(copy::set);
        return copy;
    }

    /** The merchant, known by its acquirer and merchant id; signed up with Meridian the first time it takes a Meridian card. */
    private UUID merchant(String acquirerId, String mid, String name, String currency) {
        if (mid == null) {
            return null;
        }
        jdbc.sql("""
                insert into merchants (id, acquirer_id, mid, name, currency) values (?, ?, ?, ?, ?)
                on conflict (acquirer_id, mid) do nothing""")
                .params(UUID.randomUUID(), acquirerId, mid.trim(), name, currency).update();
        return jdbc.sql("select id from merchants where acquirer_id = ? and mid = ?").params(acquirerId, mid.trim()).query(UUID.class).single();
    }

    // ---- submissions: the acquirer sends the day's Meridian sales; Meridian posts them and owes the merchant

    public record Submitted(String fileId, int accepted, List<Map<String, String>> rejected) {}

    public Submitted submit(String content) {
        ClearingFile.Parsed file;
        try {
            file = ClearingFile.parse(content);
        } catch (ClearingFile.ClearingException e) {
            throw ApiException.invalid("unreadable_file", e.getMessage());
        }
        if (!props.institutionId().equals(file.header().receiver())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "not_for_meridian", "this file isn't for Meridian");
        }
        int accepted = 0;
        List<Map<String, String>> rejected = new ArrayList<>();
        for (Record r : file.records()) {
            String reason = tx.execute(s -> post(r));
            if (reason == null) {
                accepted++;
            } else {
                rejected.add(Map.of("type", r.type().name(), "rrn", r.rrn(), "reason", reason));
            }
        }
        return new Submitted(file.header().fileId(), accepted, rejected);
    }

    private String post(Record r) {
        if (r.type() != Type.SALE && r.type() != Type.CREDIT) {
            return "Meridian takes sales and refunds";
        }
        record Auth(UUID id, UUID accountId, UUID merchantId, long billingCents, long txCents, String txCurrency,
                    String conversionRate, String status, String kind, int discountBps, String mid) {}
        var found = jdbc.sql("""
                select a.id, a.account_id, a.merchant_id, a.amount_cents as billing_cents,
                       coalesce(a.tx_amount_cents, a.amount_cents) as tx_cents,
                       coalesce(a.tx_currency, '840') as tx_currency, a.conversion_rate,
                       a.status, a.kind, m.discount_bps, m.mid
                from authorisations a join merchants m on m.id = a.merchant_id
                where a.acquirer_id = ? and a.rrn = ? for update of a""")
                .params(r.acquirerId(), r.rrn()).query(Auth.class).optional();
        if (found.isEmpty() || !"APPROVED".equals(found.get().status())) {
            return found.isPresent() && "SUBMITTED".equals(found.get().status()) ? "submitted before" : "no approved authorisation with this reference";
        }
        Auth a = found.get();
        boolean sale = r.type() == Type.SALE;
        if (sale != "PURCHASE".equals(a.kind()) || r.amountCents() > a.txCents() || !a.txCurrency().equals(r.currency())) {
            return sale ? "more than was approved" : "not a refund Meridian approved";
        }
        long txAmount = r.amountCents();
        if (USD.equals(a.txCurrency())) {
            long discount = sale ? (txAmount * a.discountBps() + 5_000) / 10_000 : 0;
            String cardmember = "cardmember:" + a.accountId();
            String merchant = "merchant:" + a.mid();
            var journal = Ledger.journal("submitted:" + r.type() + ":" + r.acquirerId() + ":" + r.rrn(), (sale ? "Sale " : "Refund ") + r.rrn());
            if (sale) {
                journal.move(txAmount - discount, merchant, cardmember).move(discount, "income:discount", cardmember);
            } else {
                journal.move(txAmount, cardmember, merchant);
            }
            ledger.post(journal);
            jdbc.sql("update authorisations set status = 'SUBMITTED', hold_cents = 0, submitted_cents = ? where id = ?")
                    .params(txAmount, a.id()).update();
            jdbc.sql("update accounts set balance_cents = balance_cents + ? where id = ?")
                    .params(sale ? txAmount : -txAmount, a.accountId()).update();
            trace.note(r.rrn(), PARTY, PARTY, "Submitted: " + (sale ? "sale" : "refund") + " of " + dollars(txAmount)
                    + (sale ? "; Meridian keeps its " + dollars(discount) + " discount and owes the merchant the rest" : ""), Map.of("merchant", a.mid()));
            return null;
        }

        // Cross-border (INR merchant, USD cardmember)
        long billUsd = txAmount == a.txCents() ? a.billingCents() : ConversionRate.convert(txAmount, a.conversionRate());
        long baseUsd = Math.max(0L, Math.min(billUsd, BigDecimal.valueOf(txAmount).divide(inrPerUsd, 0, RoundingMode.HALF_UP).longValueExact()));
        long markupUsd = billUsd - baseUsd;
        long discountInr = sale ? (txAmount * a.discountBps() + 5_000) / 10_000 : 0;
        String cardmember = "cardmember:" + a.accountId();
        String merchantInr = "merchant:" + a.mid() + ":INR";
        var usdJournal = Ledger.journal("submitted:" + r.type() + ":" + r.acquirerId() + ":" + r.rrn() + ":usd",
                (sale ? "Sale " : "Refund ") + r.rrn() + " (USD)");
        var inrJournal = Ledger.journal("submitted:" + r.type() + ":" + r.acquirerId() + ":" + r.rrn() + ":inr",
                (sale ? "Sale " : "Refund ") + r.rrn() + " (INR)");
        if (sale) {
            usdJournal.move(baseUsd, "fx:position:USD", cardmember).move(markupUsd, "income:fx-markup", cardmember);
            inrJournal.move(txAmount - discountInr, merchantInr, "fx:position:INR")
                    .move(discountInr, "income:discount:INR", "fx:position:INR");
        } else {
            usdJournal.move(baseUsd, cardmember, "fx:position:USD").move(markupUsd, cardmember, "income:fx-markup");
            inrJournal.move(txAmount, "fx:position:INR", merchantInr);
        }
        ledger.post(usdJournal);
        ledger.post(inrJournal);
        jdbc.sql("update authorisations set status = 'SUBMITTED', hold_cents = 0, submitted_cents = ? where id = ?")
                .params(txAmount, a.id()).update();
        jdbc.sql("update accounts set balance_cents = balance_cents + ? where id = ?")
                .params(sale ? billUsd : -billUsd, a.accountId()).update();
        trace.note(r.rrn(), PARTY, PARTY, "Submitted: " + (sale ? "sale" : "refund") + " of Rs." + (txAmount / 100) + "."
                + String.format("%02d", txAmount % 100) + " (" + dollars(billUsd) + ")", Map.of("merchant", a.mid()));
        return null;
    }

    // ---- paying merchants directly

    public record Payout(String id, String mid, long amountCents, long salesCents, long refundsCents, long discountCents) {}

    private record Due(UUID id, String mid, String txCurrency, long sales, long refunds, long discount) {}

    @Scheduled(fixedDelayString = "${meridian.payout-every:5m}", initialDelayString = "${meridian.payout-every:5m}")
    public List<Payout> payOut() {
        List<Due> dues = jdbc.sql("""
                select m.id, m.mid, coalesce(a.tx_currency, '840'),
                  coalesce(sum(a.submitted_cents) filter (where a.kind = 'PURCHASE'), 0),
                  coalesce(sum(a.submitted_cents) filter (where a.kind = 'REFUND'), 0),
                  coalesce(sum((a.submitted_cents * m.discount_bps + 5000) / 10000) filter (where a.kind = 'PURCHASE'), 0)
                from merchants m join authorisations a on a.merchant_id = m.id
                where a.status = 'SUBMITTED' and a.payout_id is null group by m.id, m.mid, coalesce(a.tx_currency, '840')""")
                .query((rs, n) -> new Due(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getLong(4), rs.getLong(5), rs.getLong(6)))
                .list();
        List<Payout> paid = new ArrayList<>();
        for (Due d : dues) {
            long amount = d.sales() - d.refunds() - d.discount();
            if (amount <= 0) {
                continue;
            }
            boolean inr = INR.equals(d.txCurrency());
            String currencyCode = inr ? "INR" : "USD";
            String bankAccount = inr ? BANK + ":INR" : BANK;
            String merchantAccount = "merchant:" + d.mid() + (inr ? ":INR" : "");
            String id = "mpo_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
            tx.executeWithoutResult(s -> {
                jdbc.sql("""
                        insert into payouts (id, merchant_id, amount_cents, sales_cents, refunds_cents, discount_cents, currency)
                        values (?, ?, ?, ?, ?, ?, ?)""")
                        .params(id, d.id(), amount, d.sales(), d.refunds(), d.discount(), currencyCode).update();
                jdbc.sql("""
                        update authorisations set payout_id = ?
                        where merchant_id = ? and status = 'SUBMITTED' and payout_id is null and coalesce(tx_currency, '840') = ?""")
                        .params(id, d.id(), d.txCurrency()).update();
                ledger.post(Ledger.journal("payout:" + id, "Payout to " + d.mid()).move(amount, bankAccount, merchantAccount));
            });
            paid.add(new Payout(id, d.mid(), amount, d.sales(), d.refunds(), d.discount()));
            tellGateway(id, d, amount, currencyCode);
        }
        return paid;
    }

    /** Railpay shows its merchants every payout, Meridian's too. Best effort: Meridian's own books are the record. */
    private void tellGateway(String id, Due d, long amount, String currencyCode) {
        try {
            gateway.post().uri("/internal/v1/notifications").contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("type", "payout.paid", "payoutId", id, "mid", d.mid(), "amountCents", amount, "salesCents", d.sales(),
                            "refundsCents", d.refunds(), "feesCents", d.discount(), "disputesCents", 0, "source", "meridian",
                            "currency", currencyCode))
                    .retrieve().toBodilessEntity();
        } catch (RestClientException e) {
            log.warn("Couldn't tell Railpay about Meridian payout {}: {}", id, e.getMessage());
        }
    }

    public List<Payout> payouts(String mid) {
        return jdbc.sql("""
                select p.id, m.mid, p.amount_cents, p.sales_cents, p.refunds_cents, p.discount_cents
                from payouts p join merchants m on m.id = p.merchant_id where m.mid = ? order by p.created_at desc limit 50""")
                .param(mid).query(Payout.class).list();
    }

    private static String authCode() {
        StringBuilder code = new StringBuilder(6);
        for (int i = 0; i < 6; i++) {
            code.append(CODE_CHARS.charAt(RANDOM.nextInt(CODE_CHARS.length())));
        }
        return code.toString();
    }

    static String dollars(long cents) {
        return String.format("$%d.%02d", cents / 100, cents % 100);
    }
}
