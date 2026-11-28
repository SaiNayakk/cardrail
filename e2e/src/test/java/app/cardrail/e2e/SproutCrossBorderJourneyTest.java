package app.cardrail.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Phase 6: Sprout (INR merchant) takes a payment from a USD card (Kestrel Bank) via Railpay's hosted checkout
 * and card form, converting INR to USD in Railnet with fields 6, 10 and 51 and keeping all books balanced.
 */
class SproutCrossBorderJourneyTest {

    static final String SPROUT_SECRET_KEY = System.getProperty("e2e.sproutSecretKey",
            System.getenv().getOrDefault("SPROUT_SECRET_KEY", "sk_test_preprodOnlySproutSecretKey00001"));
    static final String SPROUT_PUBLISHABLE_KEY = System.getProperty("e2e.sproutPublishableKey",
            System.getenv().getOrDefault("SPROUT_PUBLISHABLE_KEY", "pk_test_preprodOnlySprout01"));

    static Edge edge;

    @BeforeAll
    static void edge() throws InterruptedException {
        String base = Edge.baseUrl();
        assumeTrue(base != null, "no environment given (-De2e.baseUrl)");
        edge = new Edge(base);
        for (int i = 0; i < 60; i++) {
            Edge.Response quote = edge.getWithHeaders("/api/railpay/v3/fx/quote?currency=inr&amount=850000",
                    Map.of("Authorization", "Bearer " + SPROUT_SECRET_KEY));
            if (quote.status() == 200 && edge.get("/api/test-cards").status() == 200) {
                return;
            }
            Thread.sleep(1000);
        }
    }

    @Test
    @DisplayName("FX-01: Sprout cross-border INR->USD payment flows gateway, hosted checkout, acquirer, Railnet (6/10/51) and Kestrel")
    void fx01CrossBorderHostedCheckoutAndTrace() throws InterruptedException {
        Map<String, String> sproutAuth = Map.of(
                "Authorization", "Bearer " + SPROUT_SECRET_KEY,
                "Idempotency-Key", "sprout-e2e-" + UUID.randomUUID());

        Edge.Response created = edge.post("/api/railpay/v3/checkout-sessions", Map.of(
                "amount", 850_000,
                "currency", "inr",
                "description", "Sprout wallet top-up",
                "clientReferenceId", "e2e_dep_1",
                "returnUrl", "http://127.0.0.1:8280/money"), sproutAuth);
        assertThat(created.status()).isEqualTo(201);
        JsonNode session = created.body();
        String sessionId = session.get("id").asText();
        assertThat(session.get("currency").asText()).isEqualTo("inr");
        assertThat(session.get("amount").asLong()).isEqualTo(850_000);
        assertThat(session.get("billingCurrency").asText()).isEqualTo("usd");
        assertThat(session.get("billingAmount").asLong()).isEqualTo(10_200);
        assertThat(session.get("conversionRate").asText()).isEqualTo("70120000");

        String page = edge.raw(session.get("url").asText());
        assertThat(page).contains("/hosted/card-form");

        JsonNode card = edge.testCard("Debit card with $5,000");
        Edge.Response tokenResp = edge.post("/hosted/tokens", Map.of(
                "publishableKey", SPROUT_PUBLISHABLE_KEY,
                "number", card.get("number").asText(),
                // Test cards give the expiry as MM/YY, e.g. "12/30".
                "expMonth", Integer.parseInt(card.get("expiry").asText().substring(0, 2)),
                "expYear", 2000 + Integer.parseInt(card.get("expiry").asText().substring(3, 5)),
                "cvc", card.get("cvv2").asText()));
        assertThat(tokenResp.status()).isEqualTo(201);
        String token = tokenResp.body().get("id").asText();

        Edge.Response paid = edge.post("/hosted/checkout/" + sessionId + "/pay", Map.of("token", token));
        assertThat(paid.status()).isEqualTo(200);
        assertThat(paid.body().get("paymentStatus").asText()).isEqualTo("captured");
        String paymentId = paid.body().get("payment").asText();

        JsonNode payment = edge.getWithHeaders("/api/railpay/v3/payments/" + paymentId,
                Map.of("Authorization", "Bearer " + SPROUT_SECRET_KEY)).body();
        assertThat(payment.get("currency").asText()).isEqualTo("inr");
        assertThat(payment.get("amount").asLong()).isEqualTo(850_000);
        assertThat(payment.get("billingCurrency").asText()).isEqualTo("usd");
        assertThat(payment.get("billingAmount").asLong()).isEqualTo(10_200);
        assertThat(payment.get("conversionRate").asText()).isEqualTo("70120000");

        String rrn = payment.get("reference").asText();
        List<String> hops = edge.hops(rrn, 10);
        assertThat(hops).startsWith(
                "merchant>railpay note",
                "railpay>railpay-acquiring note",
                "railpay-acquiring>railnet 0100",
                "railnet>kestrel 0100",
                "kestrel>railnet 0110",
                "railnet>railpay-acquiring 0110");

        String traceJson = edge.raw("/api/trace/traces/" + rrn);
        assertThat(traceJson).contains("\"49\":\"356\"").contains("\"51\":\"840\"").contains("\"10\":\"70120000\"");

        for (String party : List.of("kestrel", "railnet", "railpay-acquiring")) {
            assertThat(edge.get("/api/books/" + party).body().get("total").asLong()).isZero();
        }
    }
}
