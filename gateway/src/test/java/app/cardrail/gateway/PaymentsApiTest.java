package app.cardrail.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.name=gateway",
        "cardrail.internal-key=test-internal-key-0123456789"})
class PaymentsApiTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:18-alpine");

    static final ObjectMapper JSON = new ObjectMapper();
    static final AtomicInteger authorisations = new AtomicInteger();
    static final AtomicInteger merchantsMade = new AtomicInteger();
    static final java.util.concurrent.atomic.AtomicBoolean stepUpConfirmed = new java.util.concurrent.atomic.AtomicBoolean();
    static final java.util.concurrent.atomic.AtomicBoolean fxUnavailable = new java.util.concurrent.atomic.AtomicBoolean();
    static final java.util.List<String> disputeAnswers = new java.util.concurrent.CopyOnWriteArrayList<>();
    static final java.util.List<Map.Entry<String, String>> webhooks = new java.util.concurrent.CopyOnWriteArrayList<>();
    static final HttpServer fakes;

    static {
        try {
            // The vault and the acquirer, faked: tokens ending in "decline" are declined cards.
            fakes = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            fakes.createContext("/internal/v1/merchants", ex -> reply(ex, 201,
                    Map.of("mid", String.format("RPA%012d", merchantsMade.incrementAndGet()))));
            fakes.createContext("/internal/v1/tokens/", ex -> {
                String token = ex.getRequestURI().getPath().split("/")[4];
                if (token.equals("tok_missing")) {
                    reply(ex, 404, Map.of("code", "not_found"));
                } else {
                    String pan = token.endsWith("decline") ? "2860010000000020" : token.endsWith("unknown") ? "2860010000009997"
                            : token.endsWith("stepup") ? "2860010000000061" : "2860010000000012";
                    reply(ex, 200, Map.of("pan", pan, "expiry", "3012", "cvc", "123", "cardRef", "crd_" + pan));
                }
            });
            fakes.createContext("/internal/v1/cards/", ex -> {
                String pan = ex.getRequestURI().getPath().split("/")[4].substring(4);
                reply(ex, 200, Map.of("pan", pan, "expiry", "3012", "cardRef", "crd_" + pan));
            });
            fakes.createContext("/internal/v1/refunds", ex -> {
                JsonNode body = JSON.readTree(ex.getRequestBody());
                reply(ex, 200, Map.of("rrn", body.get("rrn").asText(), "stan", "000002", "status", "APPROVED", "responseCode", "00",
                        "responseText", "Approved", "authCode", "RFD123"));
            });
            fakes.createContext("/internal/v1/authorisations", ex -> {
                String[] path = ex.getRequestURI().getPath().split("/");
                if (path.length == 6) {   // /internal/v1/authorisations/{rrn}/capture or /void
                    reply(ex, 200, Map.of("rrn", path[4], "status", path[5].equals("void") ? "REVERSED" : "CAPTURED"));
                    return;
                }
                if (path.length == 5) {   // GET /internal/v1/authorisations/{rrn}: the unknown ones were reversed
                    reply(ex, 200, Map.of("rrn", path[4], "kind", "PURCHASE", "status", "REVERSED", "amountCents", 1, "capturedCents", 0));
                    return;
                }
                authorisations.incrementAndGet();
                JsonNode body = JSON.readTree(ex.getRequestBody());
                String pan = body.get("pan").asText();
                String rrn = body.get("rrn").asText();
                String currency = body.path("currency").asText("USD");
                long amount = body.path("amountCents").asLong();
                long billing = "INR".equalsIgnoreCase(currency) ? Math.max(1L, Math.round(amount * 0.012)) : amount;
                String rate = "INR".equalsIgnoreCase(currency) ? "70120000" : null;
                if (pan.endsWith("0061") && !body.has("authenticationValue")) {
                    var payload = new java.util.LinkedHashMap<String, Object>();
                    payload.put("rrn", rrn);
                    payload.put("stan", "000001");
                    payload.put("status", "DECLINED");
                    payload.put("responseCode", "1A");
                    payload.put("responseText", "Cardholder authentication required");
                    payload.put("billingAmountCents", billing);
                    payload.put("billingCurrency", "USD");
                    if (rate != null) payload.put("conversionRate", rate);
                    reply(ex, 200, payload);
                } else if (pan.endsWith("9997")) {
                    reply(ex, 200, Map.of("rrn", rrn, "stan", "000001", "status", "UNKNOWN", "responseText", "No answer from the network"));
                } else if (pan.endsWith("0020")) {
                    reply(ex, 200, Map.of("rrn", rrn, "stan", "000001", "status", "DECLINED", "responseCode", "51", "responseText", "Insufficient funds"));
                } else {
                    var payload = new java.util.LinkedHashMap<String, Object>();
                    payload.put("rrn", rrn);
                    payload.put("stan", "000001");
                    payload.put("status", "APPROVED");
                    payload.put("responseCode", "00");
                    payload.put("responseText", "Approved");
                    payload.put("authCode", "QWE123");
                    payload.put("billingAmountCents", billing);
                    payload.put("billingCurrency", "USD");
                    if (rate != null) payload.put("conversionRate", rate);
                    reply(ex, 200, payload);
                }
            });
            fakes.createContext("/v1/fx/quote", ex -> {
                if (fxUnavailable.get()) {
                    reply(ex, 503, Map.of("code", "fx_unavailable", "detail", "FX rate source offline"));
                    return;
                }
                String query = ex.getRequestURI().getQuery();
                long amount = 850_000;
                for (String part : query == null ? new String[0] : query.split("&")) {
                    if (part.startsWith("amount=")) {
                        amount = Long.parseLong(part.substring("amount=".length()));
                    }
                }
                reply(ex, 200, Map.of("transactionAmount", amount, "transactionCurrency", "356",
                        "billingAmount", Math.max(1L, Math.round(amount * 0.012)), "billingCurrency", "840",
                        "conversionRate", "70120000", "baseInrPerUsd", 85.00, "markupBps", 200));
            });
            fakes.createContext("/internal/v1/disputes/", ex -> {
                disputeAnswers.add(ex.getRequestURI().getPath());
                reply(ex, 200, Map.of("status", "REPRESENTING"));
            });
            fakes.createContext("/internal/v1/directory/authentications", ex -> {
                if (ex.getRequestMethod().equals("POST")) {
                    reply(ex, 200, Map.of("issuerId", "286001", "id", "acs_test", "status", "C", "challengePath", "/acs/challenge/acs_test"));
                } else {
                    reply(ex, 200, stepUpConfirmed.get()
                            ? Map.of("id", "acs_test", "status", "Y", "value", "A".repeat(28))
                            : Map.of("id", "acs_test", "status", "PENDING"));
                }
            });
            fakes.createContext("/hooks", ex -> {
                webhooks.add(Map.entry(ex.getRequestHeaders().getFirst("Railpay-Signature"),
                        new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                ex.sendResponseHeaders(200, -1);
                ex.close();
            });
            fakes.start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static void reply(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @DynamicPropertySource
    static void wiring(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=gateway");
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        String fake = "http://127.0.0.1:" + fakes.getAddress().getPort();
        registry.add("gateway.vault-url", () -> fake);
        registry.add("gateway.acquirer-url", () -> fake);
        registry.add("gateway.network-url", () -> fake);
        registry.add("gateway.webhook-every", () -> "1h");
        registry.add("gateway.resolve-every", () -> "1h");
    }

    @AfterAll
    static void stop() {
        fakes.stop(0);
    }

    @Autowired TestRestTemplate http;
    @Autowired Merchants merchants;
    @Autowired Payments payments;
    @Autowired Webhooks sender;
    private String secretKey;
    private String webhookSecret;

    @BeforeEach
    void merchant() {
        var created = merchants.create("Test shop", "5999", "Boston", "http://127.0.0.1:" + fakes.getAddress().getPort() + "/hooks",
                null, null, null);
        secretKey = created.secretKey();
        webhookSecret = created.webhookSecret();
        webhooks.clear();
    }

    // Version 3: step-up

    @Test
    void v3WaitsForTheCardholderToConfirmThenAuthorisesAgain() throws Exception {
        stepUpConfirmed.set(false);
        var created = http.exchange("/v3/payments", HttpMethod.POST,
                new HttpEntity<>(Map.of("amount", 1999, "currency", "usd", "source", "tok_stepup"), headers(null)), String.class);
        checkedV3("POST", "/payments", created);
        JsonNode waiting = JSON.readTree(created.getBody());
        assertThat(waiting.get("status").asText()).isEqualTo("requires_action");
        assertThat(waiting.get("nextAction").get("url").asText()).isEqualTo("/acs/challenge/acs_test");
        String id = waiting.get("id").asText();
        String firstReference = waiting.get("reference").asText();

        // version 2 never sees the new status
        assertThat(JSON.readTree(v2("GET", "/payments/" + id, null, null).getBody()).get("status").asText()).isEqualTo("pending");

        var early = http.exchange("/v3/payments/" + id + "/confirm", HttpMethod.POST, new HttpEntity<>(null, headers(null)), String.class);
        assertThat(early.getStatusCode().value()).isEqualTo(409);

        stepUpConfirmed.set(true);
        var confirmed = http.exchange("/v3/payments/" + id + "/confirm", HttpMethod.POST, new HttpEntity<>(null, headers(null)), String.class);
        checkedV3("POST", "/payments/" + id + "/confirm", confirmed);
        JsonNode done = JSON.readTree(confirmed.getBody());
        assertThat(done.get("status").asText()).isEqualTo("captured");
        assertThat(done.get("reference").asText()).isNotEqualTo(firstReference);
        assertThat(done.has("nextAction")).isFalse();

        var again = http.exchange("/v3/payments/" + id + "/confirm", HttpMethod.POST, new HttpEntity<>(null, headers(null)), String.class);
        assertThat(JSON.readTree(again.getBody()).get("reference").asText()).isEqualTo(done.get("reference").asText());
    }

    @Test
    void v2DeclinesWhatV3WouldStepUp() throws Exception {
        JsonNode payment = JSON.readTree(v2("POST", "/payments", Map.of("amount", 1999, "currency", "usd", "source", "tok_stepup"), null).getBody());
        assertThat(payment.get("status").asText()).isEqualTo("declined");
        assertThat(payment.get("responseCode").asText()).isEqualTo("1A");
    }

    static final com.atlassian.oai.validator.OpenApiInteractionValidator CONTRACT_V3 =
            com.atlassian.oai.validator.OpenApiInteractionValidator.createForSpecificationUrl(
                            java.nio.file.Path.of("../contracts/gateway-v3.yaml").toUri().toString())
                    .withBasePathOverride("/v3")
                    .build();

    private static void checkedV3(String method, String path, ResponseEntity<String> response) {
        var simple = com.atlassian.oai.validator.model.SimpleResponse.Builder.status(response.getStatusCode().value())
                .withContentType(String.valueOf(response.getHeaders().getContentType()))
                .withBody(response.getBody())
                .build();
        var report = CONTRACT_V3.validateResponse("/v3" + path, com.atlassian.oai.validator.model.Request.Method.valueOf(method), simple);
        assertThat(report.getMessages()).as("v3 contract violations for %s %s", method, path).isEmpty();
    }

    // Phase 3: disputes and payouts, as the acquirer tells Railpay about them

    @Test
    void aChargebackBecomesADisputeTheMerchantCanAnswer() throws Exception {
        JsonNode payment = JSON.readTree(v2("POST", "/payments", Map.of("amount", 2500, "currency", "usd", "source", "tok_good"), null).getBody());
        String mid = merchants.authenticate("Bearer " + secretKey).acquirerMid();
        String disputeId = "dsp_" + System.nanoTime();
        var notice = Map.of("type", "dispute.created", "disputeId", disputeId, "rrn", payment.get("reference").asText(), "mid", mid,
                "amountCents", 2500, "reasonCode", "1310");

        notify(notice);
        notify(notice);   // a repeat changes nothing

        JsonNode disputes = JSON.readTree(v2("GET", "/disputes", null, null).getBody());
        assertThat(disputes.get("data")).hasSize(1);
        JsonNode dispute = disputes.get("data").get(0);
        assertThat(dispute.get("status").asText()).isEqualTo("needs_response");
        assertThat(dispute.get("reason").asText()).isEqualTo("not received");
        assertThat(dispute.get("payment").asText()).isEqualTo(payment.get("id").asText());

        JsonNode answered = JSON.readTree(v2("POST", "/disputes/" + disputeId + "/evidence", Map.of("evidence", "Signed for on delivery"), null).getBody());
        assertThat(answered.get("status").asText()).isEqualTo("under_review");
        assertThat(disputeAnswers).anyMatch(path -> path.contains(disputeId + "/answer"));
        assertThat(v2("POST", "/disputes/" + disputeId + "/accept", null, null).getStatusCode().value()).isEqualTo(409);

        notify(Map.of("type", "dispute.won", "disputeId", disputeId, "rrn", payment.get("reference").asText(), "mid", mid,
                "amountCents", 2500, "reasonCode", "1310"));
        assertThat(JSON.readTree(v2("GET", "/disputes/" + disputeId, null, null).getBody()).get("status").asText()).isEqualTo("won");

        sender.deliver();
        assertThat(webhooks.stream().map(d -> d.getValue()).filter(b -> b.contains(disputeId)))
                .anyMatch(b -> b.contains("dispute.created")).anyMatch(b -> b.contains("dispute.won"));
    }

    @Test
    void payoutsAreListedWithWhatTheyAreMadeOf() throws Exception {
        String mid = merchants.authenticate("Bearer " + secretKey).acquirerMid();
        notify(Map.of("type", "payout.paid", "payoutId", "po_" + System.nanoTime(), "mid", mid, "amountCents", 9750, "salesCents", 10000,
                "refundsCents", 0, "feesCents", 250, "disputesCents", 0));

        JsonNode payouts = JSON.readTree(v2("GET", "/payouts", null, null).getBody());
        assertThat(payouts.get("data")).hasSize(1);
        assertThat(payouts.get("data").get(0).get("amount").asLong()).isEqualTo(9750);
        assertThat(payouts.get("data").get(0).get("fees").asLong()).isEqualTo(250);
    }

    private void notify(Map<String, ?> event) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Internal-Key", "test-internal-key-0123456789");
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        var response = http.exchange("/internal/v1/notifications", HttpMethod.POST, new HttpEntity<>(event, headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(204);
    }

    // Version 2: the whole lifecycle

    @Test
    void v2CapturesAtOnceUnlessAskedNotTo() throws Exception {
        JsonNode now = JSON.readTree(v2("POST", "/payments", Map.of("amount", 1999, "currency", "usd", "source", "tok_good"), null).getBody());
        assertThat(now.get("status").asText()).isEqualTo("captured");
        assertThat(now.get("amountCaptured").asLong()).isEqualTo(1999);

        JsonNode later = JSON.readTree(v2("POST", "/payments", Map.of("amount", 1999, "currency", "usd", "source", "tok_good",
                "capture", false), null).getBody());
        assertThat(later.get("status").asText()).isEqualTo("authorised");

        JsonNode captured = JSON.readTree(v2("POST", "/payments/" + later.get("id").asText() + "/capture", Map.of("amount", 1500), null).getBody());
        assertThat(captured.get("status").asText()).isEqualTo("captured");
        assertThat(captured.get("amountCaptured").asLong()).isEqualTo(1500);
    }

    @Test
    void v2VoidsAnUncapturedPaymentButNotACapturedOne() throws Exception {
        JsonNode held = JSON.readTree(v2("POST", "/payments", Map.of("amount", 500, "currency", "usd", "source", "tok_good",
                "capture", false), null).getBody());
        JsonNode voided = JSON.readTree(v2("POST", "/payments/" + held.get("id").asText() + "/void", null, null).getBody());
        assertThat(voided.get("status").asText()).isEqualTo("voided");

        JsonNode captured = JSON.readTree(v2("POST", "/payments", Map.of("amount", 500, "currency", "usd", "source", "tok_good"), null).getBody());
        var refused = v2("POST", "/payments/" + captured.get("id").asText() + "/void", null, null);
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody()).contains("refund it instead");
    }

    @Test
    void v2RefundsPartlyThenTheRestButNeverMore() throws Exception {
        String id = JSON.readTree(v2("POST", "/payments", Map.of("amount", 1000, "currency", "usd", "source", "tok_good"), null)
                .getBody()).get("id").asText();

        JsonNode part = JSON.readTree(v2("POST", "/payments/" + id + "/refunds", Map.of("amount", 300), null).getBody());
        assertThat(part.get("status").asText()).isEqualTo("succeeded");
        assertThat(v2("POST", "/payments/" + id + "/refunds", Map.of("amount", 701), null).getBody()).contains("refund_too_large");
        JsonNode rest = JSON.readTree(v2("POST", "/payments/" + id + "/refunds", null, null).getBody());
        assertThat(rest.get("amount").asLong()).isEqualTo(700);

        JsonNode payment = JSON.readTree(v2("GET", "/payments/" + id, null, null).getBody());
        assertThat(payment.get("amountRefunded").asLong()).isEqualTo(1000);
        assertThat(payment.get("refunds")).hasSize(2);
        assertThat(v2("POST", "/payments/" + id + "/refunds", null, null).getBody()).contains("nothing_to_refund");
    }

    @Test
    void v2SendsSignedWebhooksForEachChange() throws Exception {
        String id = JSON.readTree(v2("POST", "/payments", Map.of("amount", 1000, "currency", "usd", "source", "tok_good"), null)
                .getBody()).get("id").asText();
        v2("POST", "/payments/" + id + "/refunds", Map.of("amount", 100), null);

        sender.deliver();

        var mine = webhooks.stream().filter(d -> d.getValue().contains(id)).toList();
        assertThat(mine).hasSize(2);
        for (var delivery : mine) {
            String t = delivery.getKey().split(",")[0].substring(2);
            String v1 = delivery.getKey().split(",")[1].substring(3);
            assertThat(v1).isEqualTo(Webhooks.sign(webhookSecret, t + "." + delivery.getValue()));
        }
        assertThat(JSON.readTree(mine.get(0).getValue()).get("type").asText()).isEqualTo("payment.captured");
        assertThat(JSON.readTree(mine.get(1).getValue()).get("type").asText()).isEqualTo("refund.succeeded");
        assertThat(mine.get(0).getValue()).doesNotContain("2860010000000012");

        int delivered = webhooks.size();
        sender.deliver();
        assertThat(webhooks).hasSize(delivered);   // delivered ones aren't sent again
    }

    @Test
    void anUnknownPaymentBecomesReversedOnceTheNetworkHearsTheReversal() throws Exception {
        JsonNode unknown = JSON.readTree(v2("POST", "/payments", Map.of("amount", 1000, "currency", "usd", "source", "tok_unknown"), null).getBody());
        assertThat(unknown.get("status").asText()).isEqualTo("unknown");

        payments.resolveUnknown();

        JsonNode resolved = JSON.readTree(v2("GET", "/payments/" + unknown.get("id").asText(), null, null).getBody());
        assertThat(resolved.get("status").asText()).isEqualTo("reversed");
    }

    @Test
    void v1NeverCapturesAndKeepsItsPublishedStatuses() throws Exception {
        JsonNode payment = JSON.readTree(pay("tok_good", 700, null).getBody());
        assertThat(payment.get("status").asText()).isEqualTo("authorised");
        assertThat(payment.has("amountCaptured")).isFalse();
    }

    private ResponseEntity<String> v2(String method, String path, Object body, String idempotencyKey) {
        var response = http.exchange("/v2" + path, HttpMethod.valueOf(method), new HttpEntity<>(body, headers(idempotencyKey)), String.class);
        var simple = com.atlassian.oai.validator.model.SimpleResponse.Builder.status(response.getStatusCode().value())
                .withContentType(String.valueOf(response.getHeaders().getContentType()))
                .withBody(response.getBody())
                .build();
        var report = CONTRACT_V2.validateResponse("/v2" + path, com.atlassian.oai.validator.model.Request.Method.valueOf(method), simple);
        assertThat(report.getMessages()).as("v2 contract violations for %s %s", method, path).isEmpty();
        return response;
    }

    @Test
    void authorisesAPayment() throws Exception {
        var response = pay("tok_good", 1999, null);

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        JsonNode payment = JSON.readTree(response.getBody());
        assertThat(payment.get("id").asText()).startsWith("pay_");
        assertThat(payment.get("status").asText()).isEqualTo("authorised");
        assertThat(payment.get("authCode").asText()).isEqualTo("QWE123");
        assertThat(payment.get("card").get("last4").asText()).isEqualTo("0012");
        assertThat(payment.get("reference").asText()).hasSize(12);
        assertThat(response.getBody()).doesNotContain("2860010000000012");

        var fetched = checked("GET", "/payments/" + payment.get("id").asText(), http.exchange(
                "/v1/payments/" + payment.get("id").asText(), HttpMethod.GET, new HttpEntity<>(headers(null)), String.class));
        assertThat(JSON.readTree(fetched.getBody()).get("status").asText()).isEqualTo("authorised");
    }

    @Test
    void aDeclineIsAPaymentWithItsReason() throws Exception {
        JsonNode payment = JSON.readTree(pay("tok_decline", 1999, null).getBody());
        assertThat(payment.get("status").asText()).isEqualTo("declined");
        assertThat(payment.get("declineReason").asText()).isEqualTo("Insufficient funds");
    }

    @Test
    void aRepeatWithTheSameIdempotencyKeyIsAnsweredWithoutPayingTwice() throws Exception {
        int before = authorisations.get();
        var first = pay("tok_good", 500, "order-42");
        var again = pay("tok_good", 500, "order-42");

        assertThat(authorisations.get() - before).isEqualTo(1);
        assertThat(JSON.readTree(again.getBody()).get("id")).isEqualTo(JSON.readTree(first.getBody()).get("id"));
        assertThat(again.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");

        var different = pay("tok_good", 501, "order-42");
        assertThat(different.getStatusCode().value()).isEqualTo(422);
        assertThat(different.getBody()).contains("idempotency_key_reused");
    }

    @Test
    void refusesWithoutAValidSecretKey() {
        var response = http.exchange("/v1/payments", HttpMethod.POST,
                new HttpEntity<>(Map.of("amount", 100, "currency", "usd", "source", "tok_good"), new HttpHeaders()), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(401);

        HttpHeaders wrong = new HttpHeaders();
        wrong.set("Authorization", "Bearer sk_test_nope");
        response = http.exchange("/v1/payments", HttpMethod.POST,
                new HttpEntity<>(Map.of("amount", 100, "currency", "usd", "source", "tok_good"), wrong), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void refusesUnknownTokensAndCurrencies() {
        assertThat(pay("tok_missing", 100, null).getBody()).contains("invalid_source");
        var euros = http.exchange("/v1/payments", HttpMethod.POST,
                new HttpEntity<>(Map.of("amount", 100, "currency", "eur", "source", "tok_good"), headers(null)), String.class);
        assertThat(euros.getBody()).contains("unsupported_currency");
    }

    @Test
    void v3SupportsIndianMerchantCheckoutSessionsAndConvertedPayments() throws Exception {
        var created = merchants.create("Sprout", "6211", "Bengaluru", "IN", "INR",
                "http://127.0.0.1:" + fakes.getAddress().getPort() + "/hooks", null, null, null);
        HttpHeaders sproutHeaders = new HttpHeaders();
        sproutHeaders.set("Authorization", "Bearer " + created.secretKey());

        var quote = http.exchange("/v3/fx/quote?currency=inr&amount=850000", HttpMethod.GET,
                new HttpEntity<>(sproutHeaders), String.class);
        checkedV3("GET", "/fx/quote", quote);
        assertThat(JSON.readTree(quote.getBody()).get("billingAmount").asLong()).isEqualTo(10_200);

        sproutHeaders.set("Idempotency-Key", "cs-idem-1");
        var sessionResp = http.exchange("/v3/checkout-sessions", HttpMethod.POST,
                new HttpEntity<>(Map.of("amount", 850_000, "currency", "inr", "description", "Sprout wallet top-up",
                        "clientReferenceId", "dep_1", "returnUrl", "https://sprout.example/money"), sproutHeaders),
                String.class);
        checkedV3("POST", "/checkout-sessions", sessionResp);
        JsonNode session = JSON.readTree(sessionResp.getBody());
        String csId = session.get("id").asText();
        assertThat(csId).startsWith("cs_");
        assertThat(session.get("url").asText()).isEqualTo("/hosted/checkout/" + csId);
        assertThat(session.get("billingAmount").asLong()).isEqualTo(10_200);
        assertThat(session.get("billingCurrency").asText()).isEqualTo("usd");

        HttpHeaders internal = new HttpHeaders();
        internal.set("X-Internal-Key", "test-internal-key-0123456789");
        var paid = http.exchange("/internal/v1/checkout-sessions/" + csId + "/pay", HttpMethod.POST,
                new HttpEntity<>(Map.of("token", "tok_good"), internal), String.class);
        assertThat(paid.getStatusCode().value()).isEqualTo(200);
        JsonNode paidJson = JSON.readTree(paid.getBody());
        assertThat(paidJson.get("paymentStatus").asText()).isEqualTo("captured");
        String payId = paidJson.get("payment").asText();

        var paymentResp = http.exchange("/v3/payments/" + payId, HttpMethod.GET, new HttpEntity<>(sproutHeaders), String.class);
        checkedV3("GET", "/payments/" + payId, paymentResp);
        JsonNode payment = JSON.readTree(paymentResp.getBody());
        assertThat(payment.get("currency").asText()).isEqualTo("inr");
        assertThat(payment.get("billingAmount").asLong()).isEqualTo(10_200);
        assertThat(payment.get("billingCurrency").asText()).isEqualTo("usd");
        assertThat(payment.get("conversionRate").asText()).isEqualTo("70120000");
        assertThat(payment.get("checkoutSessionId").asText()).isEqualTo(csId);
    }

    @Test
    void fxUnavailableFailsClosedAndAllowsIdempotentRetryOnceRestored() throws Exception {
        var created = merchants.create("Sprout FX Fail", "6211", "Bengaluru", "IN", "INR", null, null, null, null);
        HttpHeaders sproutHeaders = new HttpHeaders();
        sproutHeaders.set("Authorization", "Bearer " + created.secretKey());
        sproutHeaders.set("Idempotency-Key", "fx-fail-retry-1");

        fxUnavailable.set(true);
        try {
            var quote = http.exchange("/v3/fx/quote?currency=inr&amount=850000", HttpMethod.GET,
                    new HttpEntity<>(sproutHeaders), String.class);
            assertThat(quote.getStatusCode().value()).isEqualTo(503);
            assertThat(JSON.readTree(quote.getBody()).get("code").asText()).isEqualTo("fx_unavailable");

            var failedSession = http.exchange("/v3/checkout-sessions", HttpMethod.POST,
                    new HttpEntity<>(Map.of("amount", 850_000, "currency", "inr", "returnUrl", "https://sprout.example/money"),
                            sproutHeaders), String.class);
            assertThat(failedSession.getStatusCode().value()).isEqualTo(503);
            assertThat(JSON.readTree(failedSession.getBody()).get("code").asText()).isEqualTo("fx_unavailable");
        } finally {
            fxUnavailable.set(false);
        }

        var retried = http.exchange("/v3/checkout-sessions", HttpMethod.POST,
                new HttpEntity<>(Map.of("amount", 850_000, "currency", "inr", "returnUrl", "https://sprout.example/money"),
                        sproutHeaders), String.class);
        checkedV3("POST", "/checkout-sessions", retried);
        assertThat(retried.getStatusCode().value()).isEqualTo(201);
        assertThat(JSON.readTree(retried.getBody()).get("billingAmount").asLong()).isEqualTo(10_200);
    }

    /** Every answer the merchant API gives must be what the published contract says. */
    static final com.atlassian.oai.validator.OpenApiInteractionValidator CONTRACT =
            com.atlassian.oai.validator.OpenApiInteractionValidator.createForSpecificationUrl(
                            java.nio.file.Path.of("../contracts/gateway-v1.yaml").toUri().toString())
                    .withBasePathOverride("/v1")
                    .build();

    static final com.atlassian.oai.validator.OpenApiInteractionValidator CONTRACT_V2 =
            com.atlassian.oai.validator.OpenApiInteractionValidator.createForSpecificationUrl(
                            java.nio.file.Path.of("../contracts/gateway-v2.yaml").toUri().toString())
                    .withBasePathOverride("/v2")
                    .build();

    private static ResponseEntity<String> checked(String method, String path, ResponseEntity<String> response) {
        var simple = com.atlassian.oai.validator.model.SimpleResponse.Builder.status(response.getStatusCode().value())
                .withContentType(String.valueOf(response.getHeaders().getContentType()))
                .withBody(response.getBody())
                .build();
        var report = CONTRACT.validateResponse("/v1" + path, com.atlassian.oai.validator.model.Request.Method.valueOf(method), simple);
        assertThat(report.getMessages()).as("contract violations for %s %s", method, path).isEmpty();
        return response;
    }

    private ResponseEntity<String> pay(String token, long cents, String idempotencyKey) {
        return checked("POST", "/payments", http.exchange("/v1/payments", HttpMethod.POST,
                new HttpEntity<>(Map.of("amount", cents, "currency", "usd", "source", token), headers(idempotencyKey)), String.class));
    }

    private HttpHeaders headers(String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Bearer " + secretKey);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return headers;
    }
}
