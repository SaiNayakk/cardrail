package app.cardrail.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Chaos experiments: a party stops answering, slows down, restarts mid-batch, or delivers duplicate/out-of-order
 * webhooks, and the system must still never leave a cardholder charged for a failed payment, lose an approved one,
 * half-book a cross-border payment, or drift out of balance. They pause/restart containers, so they run only with
 * {@code -De2e.chaos=<compose file>} against a pre-prod nobody else is using.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ChaosTest {

    static final String SPROUT_SECRET_KEY = System.getProperty("e2e.sproutSecretKey",
            System.getenv().getOrDefault("SPROUT_SECRET_KEY", "sk_test_preprodOnlySproutSecretKey00001"));
    static final String SPROUT_PUBLISHABLE_KEY = System.getProperty("e2e.sproutPublishableKey",
            System.getenv().getOrDefault("SPROUT_PUBLISHABLE_KEY", "pk_test_preprodOnlySprout01"));
    static final String DEMOSHOP_WEBHOOK_SECRET = System.getProperty("e2e.demoshopWebhookSecret",
            System.getenv().getOrDefault("DEMOSHOP_WEBHOOK_SECRET", "whsec_preprodOnlyDemoShopWebhookSecret01"));

    static Edge edge;
    static String compose;

    @BeforeAll
    static void setUp() {
        String base = Edge.baseUrl();
        compose = System.getProperty("e2e.chaos");
        assumeTrue(base != null && compose != null && !compose.isBlank() && !compose.startsWith("${"),
                "chaos needs -De2e.baseUrl and -De2e.chaos=<compose file>");
        edge = new Edge(base);
    }

    @AfterEach
    void heal() throws Exception {
        docker("unpause", "issuing");
        docker("unpause", "network");
    }

    @Test
    @Order(1)
    @DisplayName("CHAOS-01: Kestrel Bank stops answering; Railnet stands in within its limits, and tells it once it answers again")
    void chaos01() throws Exception {
        JsonNode card = edge.testCard("Debit card with $5,000");
        docker("pause", "issuing");

        JsonNode small = edge.pay("tee", 1, card);            // $19.99: within stand-in's $100 limit
        JsonNode large = edge.pay("map", 1, card);            // $250.00: over it

        assertThat(small.get("status").asText()).isEqualTo("captured");
        assertThat(large.get("status").asText()).isEqualTo("declined");
        assertThat(large.get("responseCode").asText()).isEqualTo("91");
        assertThat(edge.notes(small.get("reference").asText())).anyMatch(n -> n.contains("stands in and approves"));

        docker("unpause", "issuing");

        // the advice reaches Kestrel Bank, which acknowledges it
        assertThat(edge.hopsIncluding(small.get("reference").asText(), "railnet>kestrel 0120", "kestrel>railnet 0130"))
                .contains("railnet>kestrel 0120", "kestrel>railnet 0130");
        // The declined one: if Railnet had sent it to Kestrel before giving up (Kestrel may approve it late), Kestrel is
        // told to reverse it. If Railnet already knew Kestrel was down, it never sent it, and there is nothing to undo.
        List<String> largeHops = edge.hops(large.get("reference").asText(), 6);
        if (largeHops.contains("railnet>kestrel 0100")) {
            assertThat(edge.hopsIncluding(large.get("reference").asText(), "railnet>kestrel 0420", "kestrel>railnet 0430"))
                    .contains("railnet>kestrel 0420", "kestrel>railnet 0430");
        } else {
            assertThat(largeHops).doesNotContain("railnet>kestrel 0420");
        }
    }

    @Test
    @Order(2)
    @DisplayName("CHAOS-02: Railnet stops answering mid-payment; the payment is unknown, then reversed once Railnet hears the reversal")
    void chaos02() throws Exception {
        JsonNode card = edge.testCard("Debit card with $5,000");
        docker("pause", "network");

        JsonNode payment = edge.pay("lamp", 1, card);
        assertThat(payment.get("status").asText()).isEqualTo("unknown");

        docker("unpause", "network");

        String status = null;
        for (int i = 0; i < 90 && !"reversed".equals(status); i++) {
            for (JsonNode p : edge.get("/api/shop/v1/payments").body().get("data")) {
                if (p.get("id").asText().equals(payment.get("id").asText())) {
                    status = p.get("status").asText();
                }
            }
            Thread.sleep(1000);
        }
        assertThat(status).isEqualTo("reversed");
        // The original arrived after all (it was waiting in the connection) and was approved; the reversal then
        // reached the issuer, so the hold is gone.
        List<String> hops = edge.hopsIncluding(payment.get("reference").asText(), "railpay-acquiring>railnet 0420", "railnet>kestrel 0420");
        assertThat(hops).contains("railpay-acquiring>railnet 0420", "railnet>kestrel 0420");
    }

    @Test
    @Order(3)
    @DisplayName("CHAOS-04: Kestrel slow beyond network timeout triggers stand-in and reconciles cleanly through clearing and settlement")
    void chaos04SlowIssuerReconciles() throws Exception {
        Thread.sleep(6_000);   // ensure Railnet sees Kestrel Bank UP before the slow request
        JsonNode card = edge.testCard("Debit card with $5,000");

        docker("pause", "issuing");
        JsonNode slowApproved = edge.pay("tee", 1, card);   // $19.99: forwarded to Kestrel, times out at 3s, Railnet stands in
        docker("unpause", "issuing");

        assertThat(slowApproved.get("status").asText()).isEqualTo("captured");
        String rrn = slowApproved.get("reference").asText();
        assertThat(edge.hopsIncluding(rrn, "railnet>kestrel 0100", "railnet>kestrel 0120", "kestrel>railnet 0130"))
                .contains("railnet>kestrel 0100", "railnet>kestrel 0120", "kestrel>railnet 0130");
        assertThat(edge.notes(rrn)).anyMatch(n -> n.contains("No answer within") && n.contains("stands in and approves"));

        List<String> notes = waitFor(() -> edge.notes(rrn),
                n -> n.stream().anyMatch(s -> s.startsWith("Posted: purchase of $19.99")), 90);
        assertThat(notes.stream().filter(s -> s.startsWith("Presented for clearing: sale of $19.99")).count()).isEqualTo(1);
        assertThat(notes.stream().filter(s -> s.startsWith("Cleared: sale of $19.99")).count()).isEqualTo(1);
        assertThat(notes.stream().filter(s -> s.startsWith("Posted: purchase of $19.99")).count()).isEqualTo(1);

        assertSettledAndBalanced(120);
    }

    @Test
    @Order(4)
    @DisplayName("CHAOS-05: FX rate source unavailable during cross-border checkout fails closed with nothing half-booked")
    void chaos05FxUnavailableFailsClosed() throws Exception {
        JsonNode beforePayments = edge.getWithHeaders("/api/railpay/v3/payments?limit=5",
                Map.of("Authorization", "Bearer " + SPROUT_SECRET_KEY)).body().path("data");
        String latestBefore = beforePayments.isEmpty() ? null : beforePayments.get(0).get("id").asText();
        String idemKey = "chaos-fx-" + UUID.randomUUID();

        docker("pause", "network");
        Edge.Response quote = edge.getWithHeaders("/api/railpay/v3/fx/quote?currency=inr&amount=850000",
                Map.of("Authorization", "Bearer " + SPROUT_SECRET_KEY));
        assertThat(quote.status()).isEqualTo(503);
        assertThat(quote.body().path("code").asText()).isEqualTo("fx_unavailable");

        Edge.Response failedSession = edge.post("/api/railpay/v3/checkout-sessions", Map.of(
                "amount", 850_000,
                "currency", "inr",
                "description", "CHAOS-05 FX outage",
                "clientReferenceId", "chaos_fx_1",
                "returnUrl", "http://127.0.0.1:8280/money"),
                Map.of("Authorization", "Bearer " + SPROUT_SECRET_KEY, "Idempotency-Key", idemKey));
        assertThat(failedSession.status()).isEqualTo(503);
        assertThat(failedSession.body().path("code").asText()).isEqualTo("fx_unavailable");

        JsonNode afterFailure = edge.getWithHeaders("/api/railpay/v3/payments?limit=5",
                Map.of("Authorization", "Bearer " + SPROUT_SECRET_KEY)).body().path("data");
        String latestAfter = afterFailure.isEmpty() ? null : afterFailure.get(0).get("id").asText();
        assertThat(latestAfter).isEqualTo(latestBefore);

        docker("unpause", "network");
        waitFor(() -> edge.get("/api/network/bin-ranges").status(), s -> s == 200, 30);

        // Idempotency key was not poisoned by the 503 failure; retrying creates and completes the session cleanly.
        Edge.Response retried = edge.post("/api/railpay/v3/checkout-sessions", Map.of(
                "amount", 850_000,
                "currency", "inr",
                "description", "CHAOS-05 FX outage",
                "clientReferenceId", "chaos_fx_1",
                "returnUrl", "http://127.0.0.1:8280/money"),
                Map.of("Authorization", "Bearer " + SPROUT_SECRET_KEY, "Idempotency-Key", idemKey));
        assertThat(retried.status()).isEqualTo(201);
        assertThat(retried.body().get("billingAmount").asLong()).isEqualTo(10_200);
        String sessionId = retried.body().get("id").asText();

        JsonNode card = edge.testCard("Debit card with $5,000");
        Edge.Response tokenResp = edge.post("/hosted/tokens", Map.of(
                "publishableKey", SPROUT_PUBLISHABLE_KEY,
                "number", card.get("number").asText(),
                "expMonth", Integer.parseInt(card.get("expiry").asText().substring(0, 2)),
                "expYear", 2000 + Integer.parseInt(card.get("expiry").asText().substring(3, 5)),
                "cvc", card.get("cvv2").asText()));
        assertThat(tokenResp.status()).isEqualTo(201);
        Edge.Response paid = edge.post("/hosted/checkout/" + sessionId + "/pay",
                Map.of("token", tokenResp.body().get("id").asText()));
        assertThat(paid.status()).isEqualTo(200);
        assertThat(paid.body().get("paymentStatus").asText()).isEqualTo("captured");

        assertBooksBalance();
    }

    @Test
    @Order(5)
    @DisplayName("CHAOS-06: duplicate and out-of-order webhooks to a merchant produce exactly-once effects")
    void chaos06DuplicateAndOutOfOrderWebhooks() throws Exception {
        JsonNode payment = edge.pay("tee", 1, edge.testCard("Debit card with $5,000"));
        String paymentId = payment.get("id").asText();
        Edge.Response refund = edge.post("/api/shop/v1/payments/" + paymentId + "/refund",
                Map.of("amount", 500, "requestId", UUID.randomUUID().toString()));
        assertThat(refund.status()).isEqualTo(200);

        JsonNode capturedEvent = waitFor(() -> {
            for (JsonNode ev : edge.get("/api/shop/v1/webhooks").body()) {
                if ("payment.captured".equals(ev.path("type").asText())
                        && paymentId.equals(ev.path("data").path("id").asText())) {
                    return ev;
                }
            }
            return null;
        }, ev -> true, 30);
        assertThat(capturedEvent).isNotNull();

        JsonNode refundEvent = waitFor(() -> {
            for (JsonNode ev : edge.get("/api/shop/v1/webhooks").body()) {
                if ("refund.succeeded".equals(ev.path("type").asText())
                        && paymentId.equals(ev.path("data").path("payment").asText())) {
                    return ev;
                }
            }
            return null;
        }, ev -> true, 30);
        assertThat(refundEvent).isNotNull();

        // Replay the real payment.captured event (fresh timestamp, same event id) -> ignored without double effect.
        String replayBody = Edge.JSON.writeValueAsString(capturedEvent);
        assertThat(postSignedWebhook(replayBody).status()).isEqualTo(200);

        // Tampered signature must be refused.
        assertThat(edge.postRaw("/api/shop/v1/webhooks", replayBody,
                Map.of("Railpay-Signature", "t=" + Instant.now().getEpochSecond() + ",v1=" + "0".repeat(64)))
                .status()).isEqualTo(400);

        JsonNode realEffect = edge.get("/api/shop/v1/webhook-effects/" + paymentId).body();
        assertThat(realEffect.get("status").asText()).isEqualTo("captured");
        assertThat(realEffect.get("capturedCents").asLong()).isEqualTo(1999);
        assertThat(realEffect.get("refundedCents").asLong()).isEqualTo(500);
        assertThat(realEffect.get("appliedEvents").asInt()).isEqualTo(2);

        // Out-of-order + duplicate delivery sequence: refund.succeeded -> payment.captured -> stale payment.authorised -> duplicate refund.
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String synPay = "pay_chaos_" + suffix;
        String synRef = "re_chaos_" + suffix;
        String refundPayload = "{\"id\":\"evt_c6_r1_" + suffix + "\",\"object\":\"event\",\"type\":\"refund.succeeded\","
                + "\"data\":{\"id\":\"" + synRef + "\",\"payment\":\"" + synPay + "\",\"amount\":450}}";
        String capturePayload = "{\"id\":\"evt_c6_c1_" + suffix + "\",\"object\":\"event\",\"type\":\"payment.captured\","
                + "\"data\":{\"id\":\"" + synPay + "\",\"amount\":1000,\"amountCaptured\":1000}}";
        String staleAuthPayload = "{\"id\":\"evt_c6_a1_" + suffix + "\",\"object\":\"event\",\"type\":\"payment.authorised\","
                + "\"data\":{\"id\":\"" + synPay + "\",\"amount\":1000}}";
        String duplicateRefundPayload = "{\"id\":\"evt_c6_r2_" + suffix + "\",\"object\":\"event\",\"type\":\"refund.succeeded\","
                + "\"data\":{\"id\":\"" + synRef + "\",\"payment\":\"" + synPay + "\",\"amount\":450}}";

        assertThat(postSignedWebhook(refundPayload).status()).isEqualTo(200);
        assertThat(postSignedWebhook(capturePayload).status()).isEqualTo(200);
        assertThat(postSignedWebhook(staleAuthPayload).status()).isEqualTo(200);
        assertThat(postSignedWebhook(refundPayload).status()).isEqualTo(200);
        assertThat(postSignedWebhook(duplicateRefundPayload).status()).isEqualTo(200);

        JsonNode synEffect = edge.get("/api/shop/v1/webhook-effects/" + synPay).body();
        assertThat(synEffect.get("status").asText()).isEqualTo("captured");
        assertThat(synEffect.get("capturedCents").asLong()).isEqualTo(1000);
        assertThat(synEffect.get("refundedCents").asLong()).isEqualTo(450);
        assertThat(synEffect.get("appliedEvents").asInt()).isEqualTo(2);
    }

    @Test
    @Order(6)
    @DisplayName("CHAOS-07: network restarts mid-clearing; clearing resumes with no duplicate or missing records")
    void chaos07NetworkRestartMidClearing() throws Exception {
        JsonNode card = edge.testCard("Debit card with $5,000");
        List<String> rrns = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            rrns.add(edge.pay("sticker", 1, card).get("reference").asText());
        }
        // Include a cross-border INR->USD payment in the batch across the restart.
        Edge.Response inrToken = edge.post("/hosted/tokens", Map.of(
                "publishableKey", SPROUT_PUBLISHABLE_KEY,
                "number", card.get("number").asText(),
                "expMonth", Integer.parseInt(card.get("expiry").asText().substring(0, 2)),
                "expYear", 2000 + Integer.parseInt(card.get("expiry").asText().substring(3, 5)),
                "cvc", card.get("cvv2").asText()));
        assertThat(inrToken.status()).isEqualTo(201);
        Edge.Response inrPay = edge.post("/api/railpay/v3/payments", Map.of(
                "amount", 8500, "currency", "inr", "source", inrToken.body().get("id").asText(), "capture", true),
                Map.of("Authorization", "Bearer " + SPROUT_SECRET_KEY, "Idempotency-Key", "c7-inr-" + UUID.randomUUID()));
        assertThat(inrPay.status()).isEqualTo(201);
        rrns.add(inrPay.body().get("reference").asText());

        docker("restart", "network");
        waitFor(() -> edge.get("/api/network/bin-ranges").status(), s -> s == 200, 60);

        for (int i = 0; i < 2; i++) {
            rrns.add(edge.pay("sticker", 1, card).get("reference").asText());
        }

        for (String rrn : rrns) {
            List<String> notes = waitFor(() -> edge.notes(rrn),
                    n -> n.stream().anyMatch(s -> s.startsWith("Posted: purchase")), 120);
            assertThat(notes.stream().filter(s -> s.startsWith("Presented for clearing: sale")).count())
                    .as("presented once for " + rrn).isEqualTo(1);
            assertThat(notes.stream().filter(s -> s.startsWith("Cleared: sale")).count())
                    .as("cleared once for " + rrn).isEqualTo(1);
            assertThat(notes.stream().filter(s -> s.startsWith("Posted: purchase")).count())
                    .as("posted once for " + rrn).isEqualTo(1);
        }

        assertSettledAndBalanced(120);
    }

    @Test
    @Order(99)
    @DisplayName("CHAOS-03: after every experiment, payments work normally again")
    void chaos03() throws Exception {
        Thread.sleep(6_000);   // one echo round, so Railnet sees Kestrel Bank answering
        JsonNode payment = edge.pay("sticker", 1, edge.testCard("Debit card with $5,000"));
        assertThat(payment.get("status").asText()).isEqualTo("captured");
        assertThat(edge.notes(payment.get("reference").asText())).noneMatch(n -> n.contains("stands in"));
    }

    private void assertSettledAndBalanced(int seconds) throws InterruptedException {
        Map<String, Long> dues = waitFor(() -> {
            JsonNode rn = edge.get("/api/books/railnet").body().get("accounts");
            JsonNode acq = edge.get("/api/books/railpay-acquiring").body().get("accounts");
            JsonNode kes = edge.get("/api/books/kestrel").body().get("accounts");
            return Map.of(
                    "railnet member:400101", rn.path("member:400101").asLong(0),
                    "railnet member:400101:INR", rn.path("member:400101:INR").asLong(0),
                    "railnet member:286001", rn.path("member:286001").asLong(0),
                    "acquirer due:railnet", acq.path("due:railnet").asLong(0),
                    "acquirer due:railnet:INR", acq.path("due:railnet:INR").asLong(0),
                    "kestrel due:railnet", kes.path("due:railnet").asLong(0));
        }, d -> d.values().stream().allMatch(v -> v == 0), seconds);
        assertThat(dues).allSatisfy((account, amount) -> assertThat(amount).as(account).isZero());
        assertBooksBalance();
    }

    private void assertBooksBalance() {
        for (String party : List.of("kestrel", "railnet", "railpay-acquiring")) {
            JsonNode books = edge.get("/api/books/" + party).body();
            assertThat(books.get("total").asLong()).as(party + "'s books total").isZero();
            long usdSum = 0;
            long inrSum = 0;
            var fields = books.get("accounts").fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (entry.getKey().endsWith(":INR")) {
                    inrSum += entry.getValue().asLong();
                } else {
                    usdSum += entry.getValue().asLong();
                }
            }
            assertThat(usdSum).as(party + " USD books").isZero();
            assertThat(inrSum).as(party + " INR books").isZero();
        }
    }

    private Edge.Response postSignedWebhook(String rawBody) {
        long t = Instant.now().getEpochSecond();
        String sig = "t=" + t + ",v1=" + hmac(DEMOSHOP_WEBHOOK_SECRET, t + "." + rawBody);
        return edge.postRaw("/api/shop/v1/webhooks", rawBody, Map.of("Railpay-Signature", sig));
    }

    private static String hmac(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> T waitFor(Supplier<T> read, Predicate<T> done, int seconds) throws InterruptedException {
        long until = System.nanoTime() + seconds * 1_000_000_000L;
        T value = null;
        while (true) {
            try {
                value = read.get();
                if (value != null && done.test(value)) {
                    return value;
                }
            } catch (IllegalStateException slow) {
                // try again
            }
            if (System.nanoTime() > until) {
                return value;
            }
            Thread.sleep(1000);
        }
    }

    private static void docker(String action, String service) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("docker", "compose", "-f", compose, action, service).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        if (!p.waitFor(Duration.ofSeconds(60).toSeconds(), TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
    }
}
