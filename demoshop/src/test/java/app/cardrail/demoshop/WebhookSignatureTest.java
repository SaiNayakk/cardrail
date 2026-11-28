package app.cardrail.demoshop;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookSignatureTest {

    private final ShopController shop = new ShopController(
            new ShopController.ShopProperties("http://127.0.0.1:1", "sk_test_x", "pk_test_x", "whsec_test"), new ObjectMapper());

    private final String body = "{\"id\":\"evt_1\",\"type\":\"payment.captured\"}";
    private final Instant now = Instant.parse("2026-11-02T10:00:00Z");

    @Test
    void believesARecentCorrectSignature() {
        long t = now.getEpochSecond();
        String header = "t=" + t + ",v1=" + ShopController.hmac("whsec_test", t + "." + body);
        assertThat(shop.verified(header, body, now)).isTrue();
    }

    @Test
    void refusesATamperedBodyAWrongSecretAndAnOldDelivery() {
        long t = now.getEpochSecond();
        assertThat(shop.verified("t=" + t + ",v1=" + ShopController.hmac("whsec_test", t + "." + body), body + " ", now)).isFalse();
        assertThat(shop.verified("t=" + t + ",v1=" + ShopController.hmac("whsec_other", t + "." + body), body, now)).isFalse();
        long old = t - 600;
        assertThat(shop.verified("t=" + old + ",v1=" + ShopController.hmac("whsec_test", old + "." + body), body, now)).isFalse();
        assertThat(shop.verified(null, body, now)).isFalse();
        assertThat(shop.verified("v1=abc", body, now)).isFalse();
    }

    @Test
    void duplicateAndOutOfOrderWebhooksHaveExactlyOnceEffects() throws Exception {
        String refundEvent = "{\"id\":\"evt_r1\",\"type\":\"refund.succeeded\",\"data\":{\"id\":\"re_1\",\"payment\":\"pay_1\",\"amount\":450}}";
        String capturedEvent = "{\"id\":\"evt_c1\",\"type\":\"payment.captured\",\"data\":{\"id\":\"pay_1\",\"amount\":1000,\"amountCaptured\":1000}}";
        String staleAuthorised = "{\"id\":\"evt_a1\",\"type\":\"payment.authorised\",\"data\":{\"id\":\"pay_1\",\"amount\":1000}}";
        String duplicateRefundNewId = "{\"id\":\"evt_r2\",\"type\":\"refund.succeeded\",\"data\":{\"id\":\"re_1\",\"payment\":\"pay_1\",\"amount\":450}}";

        assertThat(deliver(refundEvent).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(deliver(capturedEvent).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(deliver(capturedEvent).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(deliver(staleAuthorised).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(deliver(duplicateRefundNewId).getStatusCode()).isEqualTo(HttpStatus.OK);

        var effect = shop.webhookEffect("pay_1");
        assertThat(effect.status()).isEqualTo("captured");
        assertThat(effect.capturedCents()).isEqualTo(1000);
        assertThat(effect.refundedCents()).isEqualTo(450);
        assertThat(effect.appliedEvents()).isEqualTo(2);
        assertThat(shop.webhooks()).hasSize(4);

        String disputeWon = "{\"id\":\"evt_dw1\",\"type\":\"dispute.won\",\"data\":{\"id\":\"dsp_1\"}}";
        String disputeCreated = "{\"id\":\"evt_dc1\",\"type\":\"dispute.created\",\"data\":{\"id\":\"dsp_1\"}}";
        assertThat(deliver(disputeWon).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(deliver(disputeCreated).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(shop.disputeEffect("dsp_1").status()).isEqualTo("won");
        assertThat(shop.disputeEffect("dsp_1").appliedEvents()).isEqualTo(1);
    }

    private org.springframework.http.ResponseEntity<Void> deliver(String payload) throws Exception {
        long t = Instant.now().getEpochSecond();
        String sig = "t=" + t + ",v1=" + ShopController.hmac("whsec_test", t + "." + payload);
        return shop.webhook(sig, payload);
    }
}
