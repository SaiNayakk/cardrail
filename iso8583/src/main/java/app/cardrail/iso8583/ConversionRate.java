package app.cardrail.iso8583;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * ISO 8583 field 10 conversion rate ({@code n 8}): one scale digit giving the number of decimal
 * places from the right, followed by seven mantissa digits.
 *
 * <p>Example: {@code "70120000"} has scale 7 and mantissa {@code 0120000}, meaning {@code 0.0120000}
 * (billing minor units per transaction minor unit).
 */
public final class ConversionRate {

    private static final int MANTISSA_DIGITS = 7;

    private ConversionRate() {}

    /** Encodes a positive rate into an 8-digit field 10 string. */
    public static String encode(BigDecimal rate) {
        if (rate == null || rate.signum() <= 0) {
            throw new IllegalArgumentException("conversion rate must be positive: " + rate);
        }
        int scale = MANTISSA_DIGITS;
        BigDecimal scaled = rate.movePointRight(scale).setScale(0, RoundingMode.HALF_UP);
        while (scaled.toPlainString().length() > MANTISSA_DIGITS && scale > 0) {
            scale--;
            scaled = rate.movePointRight(scale).setScale(0, RoundingMode.HALF_UP);
        }
        String digits = scaled.toPlainString();
        if (digits.length() > MANTISSA_DIGITS) {
            throw new IllegalArgumentException("rate overflows field 10: " + rate);
        }
        return scale + String.format("%07d", scaled.longValueExact());
    }

    /** Decodes an 8-digit field 10 string into a {@link BigDecimal} multiplier. */
    public static BigDecimal decode(String field10) {
        if (field10 == null || field10.length() != 8) {
            throw new IllegalArgumentException("field 10 must be 8 digits: " + field10);
        }
        for (int i = 0; i < 8; i++) {
            if (!Character.isDigit(field10.charAt(i))) {
                throw new IllegalArgumentException("field 10 must contain digits only: " + field10);
            }
        }
        int scale = field10.charAt(0) - '0';
        long mantissa = Long.parseLong(field10.substring(1));
        if (mantissa == 0) {
            throw new IllegalArgumentException("field 10 mantissa must be non-zero: " + field10);
        }
        return BigDecimal.valueOf(mantissa, scale);
    }

    /** Converts minor units from the transaction currency to cardholder billing minor units. */
    public static long convert(long transactionMinorUnits, String field10) {
        BigDecimal converted = BigDecimal.valueOf(transactionMinorUnits).multiply(decode(field10));
        return Math.max(1L, converted.setScale(0, RoundingMode.HALF_UP).longValueExact());
    }
}
