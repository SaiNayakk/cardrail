package app.cardrail.gateway;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayUnitTest {

    @Test
    void webhookSignaturesAreDeterministicHmacSha256Hex() {
        String sig1 = Webhooks.sign("whsec_test_123", "1700000000.{\"id\":\"evt_1\"}");
        String sig2 = Webhooks.sign("whsec_test_123", "1700000000.{\"id\":\"evt_1\"}");
        String sigOther = Webhooks.sign("whsec_test_999", "1700000000.{\"id\":\"evt_1\"}");

        assertThat(sig1).hasSize(64).matches("[0-9a-f]{64}").isEqualTo(sig2).isNotEqualTo(sigOther);
    }

    @Test
    void paymentViewExposesCrossBorderBillingFieldsOnlyWhenConverted() {
        Instant now = Instant.parse("2026-11-02T10:00:00Z");
        Payments.Payment usd = new Payments.Payment("pay_usd", "mer_1", 1999, "USD", "Tee", "CAPTURED",
                "kestrel", "286001", "0012", "630612000001", "ABC123", "00", null, true, 1999, 0, "crd_1",
                1999L, "USD", null, null, now, now);
        PaymentView usdView = PaymentView.of(usd, List.of());
        assertThat(usdView.currency()).isEqualTo("usd");
        assertThat(usdView.billingAmount()).isNull();
        assertThat(usdView.billingCurrency()).isNull();
        assertThat(usdView.conversionRate()).isNull();

        Payments.Payment inr = new Payments.Payment("pay_inr", "mer_2", 850_000, "INR", "Sprout top-up", "CAPTURED",
                "kestrel", "286001", "0012", "630612000002", "XYZ789", "00", null, true, 850_000, 0, "crd_1",
                10_200L, "USD", "70120000", "cs_123", now, now);
        PaymentView inrView = PaymentView.of(inr, List.of());
        assertThat(inrView.currency()).isEqualTo("inr");
        assertThat(inrView.amount()).isEqualTo(850_000);
        assertThat(inrView.billingAmount()).isEqualTo(10_200);
        assertThat(inrView.billingCurrency()).isEqualTo("usd");
        assertThat(inrView.conversionRate()).isEqualTo("70120000");
        assertThat(inrView.checkoutSessionId()).isEqualTo("cs_123");
    }
}
