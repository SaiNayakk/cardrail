package app.cardrail.network;

import app.cardrail.common.iso.IsoLink;
import app.cardrail.common.trace.TraceReporter;
import app.cardrail.iso8583.Iso8583Codec;
import app.cardrail.iso8583.IsoMessage;
import app.cardrail.iso8583.MessageSpec;
import app.cardrail.iso8583.ResponseCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SwitchFxFailureTest {

    @Test
    void failsClosedWhenFxSourceIsUnavailableWithoutStoringOrForwarding() {
        NetworkProperties props = new NetworkProperties("900001", "127.0.0.1", 0, Duration.ofSeconds(1),
                Duration.ofSeconds(5), "cHJlcHJvZC1vbmx5LW5ldHdvcmsta2V5LTAwMDAwMDU=", Map.of(), "", "",
                new NetworkProperties.Fx(new BigDecimal("85.00"), 200));

        AtomicBoolean touchedStore = new AtomicBoolean();
        AtomicBoolean touchedLink = new AtomicBoolean();

        FxRates failingFx = new FxRates(props) {
            @Override
            public Quote quote(String numericCurrency, long transactionMinorUnits) {
                throw new IllegalStateException("fx feed offline");
            }
        };
        Routing routing = Mockito.mock(Routing.class);
        when(routing.isAcquirer("400101")).thenReturn(true);

        NetworkStore store = new NetworkStore(null) {
            @Override
            public Optional<Answer> answer(String acquirerId, String rrn, String acquirerStan) {
                touchedStore.set(true);
                return Optional.empty();
            }

            @Override
            public boolean requested(String acquirerId, String rrn, String acquirerStan, String issuerId,
                                     String networkStan, String pan, byte[] panHash, String mti, long amountCents,
                                     String currency, long billingAmountCents, String billingCurrency,
                                     String conversionRate) {
                touchedStore.set(true);
                return true;
            }
        };
        IssuerLinks links = new IssuerLinks(props, null) {
            @Override
            public Optional<IsoLink> link(String issuerId) {
                touchedLink.set(true);
                return Optional.empty();
            }
        };

        Switch sw = new Switch(props, routing, links, new IssuerHealth(props, links), null, store, null,
                new Iso8583Codec(MessageSpec.RAILNET), new TraceReporter("railnet", "", "", new ObjectMapper()), failingFx);

        IsoMessage request = new IsoMessage("0100")
                .set(2, "2860010000000012")
                .set(3, "000000")
                .set(4, "000000850000")
                .set(11, "000001")
                .set(32, "400101")
                .set(37, "630612000001")
                .set(49, "356");

        IsoMessage response = sw.authorise(request, "railpay-acquiring");

        assertThat(response.mti()).isEqualTo("0110");
        assertThat(response.get(39)).isEqualTo(ResponseCode.SYSTEM_ERROR);
        assertThat(touchedStore).isFalse();
        assertThat(touchedLink).isFalse();
        verify(routing, never()).route(anyString());
    }
}
