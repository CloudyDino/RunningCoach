import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.Random;

/**
 * Differential oracle for the Rust decimal_format port (issue #22 parity strategy).
 *
 * Replicates the JVM actuals from app/src/main/kotlin/com/runningcoach/domain/Format.kt exactly:
 *   formatDecimal        = BigDecimal.valueOf(v).setScale(2, HALF_UP).stripTrailingZeros().toPlainString()
 *   formatOneDecimal     = String.format(Locale.ROOT, "%.1f", v)
 *   distanceFigure       = MI: formatOneDecimal(m/1609.344); KM: formatDecimal(BigDecimal.valueOf(m/1000).setScale(1, HALF_UP).toDouble())
 *   roundIntegralDecimal = BigDecimal.valueOf(v).setScale(0, mode).toDouble()
 *   ceilingOneDecimal    = BigDecimal.valueOf(v).setScale(1, CEILING).stripTrailingZeros().toPlainString()
 *
 * Emits one TSV line per finite double:
 *   bitsHex \t formatDecimal \t formatOneDecimal \t distanceKM \t distanceMI \t
 *   roundHalfUpBits \t roundFloorBits \t roundCeilingBits \t ceilingOneDecimal
 *
 * Corpus: curated edge cases + 5000 doubles from Random(4893) + 5000 from Random(9348),
 * mirroring the two synthetic corpora of DecimalFormatTest (Kotlin's Random is not
 * reproducible in Java, so the seeds are reused with java.util.Random instead).
 */
public class Oracle {
    enum DecimalRounding { HALF_UP, FLOOR, CEILING }

    static String formatDecimal(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    static String formatOneDecimal(double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    static String distanceFigure(double metres, String unit) {
        if (unit.equals("MI")) return formatOneDecimal(metres / 1609.344);
        return formatDecimal(BigDecimal.valueOf(metres / 1000.0).setScale(1, RoundingMode.HALF_UP).doubleValue());
    }

    static double roundIntegralDecimal(double v, DecimalRounding mode) {
        RoundingMode rm = switch (mode) {
            case HALF_UP -> RoundingMode.HALF_UP;
            case FLOOR -> RoundingMode.FLOOR;
            case CEILING -> RoundingMode.CEILING;
        };
        return BigDecimal.valueOf(v).setScale(0, rm).doubleValue();
    }

    static String ceilingOneDecimal(double v) {
        return BigDecimal.valueOf(v).setScale(1, RoundingMode.CEILING).stripTrailingZeros().toPlainString();
    }

    static String hexBits(double v) {
        return String.format("%016x", Double.doubleToRawLongBits(v));
    }

    public static void main(String[] args) throws Exception {
        StringBuilder sb = new StringBuilder();
        double[] edges = {
            1.005, -1.005, 9.95, -0.001, -0.0, 1e-7, 1e23, 999999999999999872.0,
            35.31, 35.3, -35.31, -1.5, -1.1, 1.1, 0.0, 0.1, 0.2, 0.3, 1.0, 2.5, -2.5, 0.5, -0.5,
            1609.344, 1250.0, 1000.0, 400.0, 999.0, 1200.0, 123456789.0, 1e-4, 1e-3, 1e21,
            Double.MAX_VALUE, Double.MIN_VALUE, 4.9e-324, Double.MIN_NORMAL,
            0.49999999999999994, 2.675, 8.835, 1.0005, 0.12345, 543.2, 543.5, 542.5,
            123456789012345.0, 1234567890123456.0, 1e16, 1e17, 9007199254740993.0,
            -999999999999999872.0, 0.1 + 0.2, 1e308, -1e308, 5e-324,
            123.456, -123.456, 0.000001, -0.000001, 9.999999999999999,
            1.7976931348623157e308, -1.7976931348623157e308, 2.2250738585072014e-308,
            1e15, 1e15 + 1, 1e15 + 2, 0.30000000000000004, 1.0000000000000002,
            60.0, 65.0, 270.0, 3900.0, 86400.0, 59.999999, 60.000001,
        };
        for (double v : edges) {
            if (!Double.isFinite(v)) continue;
            sb.append(line(v));
        }
        for (long seed : new long[] {4893L, 9348L}) {
            Random random = new Random(seed);
            for (int i = 0; i < 5000; i++) {
                double v = Double.longBitsToDouble(random.nextLong());
                if (Double.isFinite(v)) sb.append(line(v));
            }
        }
        System.out.print(sb);
    }

    static String line(double v) {
        return hexBits(v) + "\t"
            + formatDecimal(v) + "\t"
            + formatOneDecimal(v) + "\t"
            + distanceFigure(v, "KM") + "\t"
            + distanceFigure(v, "MI") + "\t"
            + hexBits(roundIntegralDecimal(v, DecimalRounding.HALF_UP)) + "\t"
            + hexBits(roundIntegralDecimal(v, DecimalRounding.FLOOR)) + "\t"
            + hexBits(roundIntegralDecimal(v, DecimalRounding.CEILING)) + "\t"
            + ceilingOneDecimal(v) + "\n";
    }
}