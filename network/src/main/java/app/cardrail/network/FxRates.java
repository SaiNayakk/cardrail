package app.cardrail.network;

import app.cardrail.iso8583.ConversionRate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * Deterministic simulated FX source for Railnet cross-border transactions (INR -> USD billing with markup).
 */
@Component
public class FxRates {

    public static final String USD = "840";
    public static final String INR = "356";

    private static final BigDecimal BPS_DENOMINATOR = BigDecimal.valueOf(10_000);

    public record Quote(
            long transactionAmount,
            String transactionCurrency,
            long billingAmount,
            String billingCurrency,
            String conversionRate,
            long baseBillingAmount,
            long markupAmount,
            BigDecimal baseInrPerUsd,
            int markupBps) {}

    private final BigDecimal inrPerUsd;
    private final int markupBps;
    private final String inrToUsdRateField10;

    public FxRates(NetworkProperties props) {
        NetworkProperties.Fx fx = props.effectiveFx();
        this.inrPerUsd = fx.inrPerUsd();
        this.markupBps = fx.markupBps();
        BigDecimal markupFactor = BigDecimal.ONE.add(BigDecimal.valueOf(markupBps).divide(BPS_DENOMINATOR, 8, RoundingMode.HALF_UP));
        BigDecimal effectiveRate = markupFactor.divide(inrPerUsd, 10, RoundingMode.HALF_UP);
        this.inrToUsdRateField10 = ConversionRate.encode(effectiveRate);
    }

    /** Quotes cardholder billing in USD for a transaction in {@code numericCurrency} ("840" or "356"). */
    public Quote quote(String numericCurrency, long transactionMinorUnits) {
        if (transactionMinorUnits <= 0) {
            throw new IllegalArgumentException("amount must be positive: " + transactionMinorUnits);
        }
        if (USD.equals(numericCurrency)) {
            return new Quote(transactionMinorUnits, USD, transactionMinorUnits, USD, null,
                    transactionMinorUnits, 0L, inrPerUsd, 0);
        }
        if (!INR.equals(numericCurrency)) {
            throw new IllegalArgumentException("unsupported transaction currency: " + numericCurrency);
        }
        long billingUsd = ConversionRate.convert(transactionMinorUnits, inrToUsdRateField10);
        long baseUsd = Math.max(1L, BigDecimal.valueOf(transactionMinorUnits)
                .divide(inrPerUsd, 0, RoundingMode.HALF_UP)
                .longValueExact());
        if (baseUsd > billingUsd) {
            baseUsd = billingUsd;
        }
        long markupUsd = billingUsd - baseUsd;
        return new Quote(transactionMinorUnits, INR, billingUsd, USD, inrToUsdRateField10,
                baseUsd, markupUsd, inrPerUsd, markupBps);
    }

    /** Computes the base + markup split for a previously quoted billing amount using configured FX parameters. */
    public long[] splitBaseAndMarkup(long transactionInrPaise, long billingUsdCents) {
        long baseUsd = BigDecimal.valueOf(transactionInrPaise)
                .divide(inrPerUsd, 0, RoundingMode.HALF_UP)
                .longValueExact();
        baseUsd = Math.max(0L, Math.min(billingUsdCents, baseUsd));
        return new long[] {baseUsd, billingUsdCents - baseUsd};
    }

    /** Converts USD cents to INR paise at the configured spot rate (without markup). */
    public long usdCentsToInrPaise(long usdCents) {
        if (usdCents == 0) {
            return 0L;
        }
        return BigDecimal.valueOf(usdCents).multiply(inrPerUsd, MathContext.DECIMAL128)
                .setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    public BigDecimal inrPerUsd() {
        return inrPerUsd;
    }

    public int markupBps() {
        return markupBps;
    }

    public String inrToUsdRateField10() {
        return inrToUsdRateField10;
    }
}
