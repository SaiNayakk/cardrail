package app.cardrail.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Onboards Sprout as an Indian brokerage/wallet top-up merchant settling in INR when configured via environment or
 * config properties. Keys and webhook secrets come strictly from configuration.
 */
@Component
class SproutMerchant implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SproutMerchant.class);

    private final GatewayProperties props;
    private final Merchants merchants;

    SproutMerchant(GatewayProperties props, Merchants merchants) {
        this.props = props;
        this.merchants = merchants;
    }

    @Override
    public void run(ApplicationArguments args) {
        var sprout = props.sprout();
        if (sprout == null) {
            return;
        }
        boolean hasSecret = sprout.secretKey() != null && !sprout.secretKey().isBlank();
        boolean hasPub = sprout.publishableKey() != null && !sprout.publishableKey().isBlank();
        if (!sprout.enabled() && (!hasSecret || !hasPub)) {
            return;
        }
        if (!hasSecret || !sprout.secretKey().startsWith("sk_") || !hasPub || !sprout.publishableKey().startsWith("pk_")) {
            log.warn("Sprout merchant onboarding is enabled but SPROUT_SECRET_KEY / SPROUT_PUBLISHABLE_KEY are missing or invalid");
            return;
        }
        String name = sprout.name() == null || sprout.name().isBlank() ? "Sprout" : sprout.name();
        String mcc = sprout.mcc() == null || sprout.mcc().isBlank() ? "6211" : sprout.mcc();
        String city = sprout.city() == null || sprout.city().isBlank() ? "Bengaluru" : sprout.city();
        String webhookUrl = sprout.webhookUrl() == null || sprout.webhookUrl().isBlank() ? null : sprout.webhookUrl();
        String webhookSecret = sprout.webhookSecret() == null || sprout.webhookSecret().isBlank() ? null : sprout.webhookSecret();

        Thread.ofPlatform().name("sprout-merchant-signup").daemon().start(() -> {
            for (int attempt = 1; ; attempt++) {
                try {
                    if (!merchants.secretKeyExists(sprout.secretKey())) {
                        merchants.create(name, mcc, city, "IN", "INR", webhookUrl, sprout.secretKey(),
                                sprout.publishableKey(), webhookSecret);
                        log.info("Onboarded Sprout merchant (INR, MCC {}, {})", mcc, city);
                    } else if (webhookUrl != null && webhookSecret != null) {
                        merchants.setWebhook(sprout.secretKey(), webhookUrl, webhookSecret);
                    }
                    return;
                } catch (RuntimeException e) {
                    if (attempt % 10 == 1) {
                        log.info("Can't onboard Sprout merchant yet ({}); trying again", e.getMessage());
                    }
                    try {
                        Thread.sleep(3_000);
                    } catch (InterruptedException interrupted) {
                        return;
                    }
                }
            }
        });
    }
}
