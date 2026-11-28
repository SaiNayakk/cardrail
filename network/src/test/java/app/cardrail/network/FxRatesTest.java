package app.cardrail.network;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FxRatesTest {

    private static NetworkProperties props(String rate, int markupBps) {
        return new NetworkProperties("900001", "127.0.0.1", 9204, Duration.ofSeconds(3), Duration.ofSeconds(5),
                "", Map.of(), "", "", new NetworkProperties.Fx(new BigDecimal(rate), markupBps));
    }

    @Test
    void quotesInrToUsdWithConfiguredRateAndMarkup() {
        FxRates fx = new FxRates(props("85.00", 200));

        FxRates.Quote q = fx.quote(FxRates.INR, 850_000);

        assertThat(q.transactionAmount()).isEqualTo(850_000);
        assertThat(q.transactionCurrency()).isEqualTo("356");
        assertThat(q.billingAmount()).isEqualTo(10_200);
        assertThat(q.billingCurrency()).isEqualTo("840");
        assertThat(q.conversionRate()).isEqualTo("70120000");
        assertThat(q.baseBillingAmount()).isEqualTo(10_000);
        assertThat(q.markupAmount()).isEqualTo(200);
        assertThat(fx.usdCentsToInrPaise(26)).isEqualTo(2_210);
    }

    @Test
    void leavesUsdAmountsUnchangedAndRejectsUnknownCurrency() {
        FxRates fx = new FxRates(props("85.00", 200));

        FxRates.Quote usd = fx.quote(FxRates.USD, 1_999);
        assertThat(usd.billingAmount()).isEqualTo(1_999);
        assertThat(usd.conversionRate()).isNull();
        assertThat(usd.markupAmount()).isZero();

        assertThatThrownBy(() -> fx.quote("978", 100)).hasMessageContaining("unsupported");
    }
}
