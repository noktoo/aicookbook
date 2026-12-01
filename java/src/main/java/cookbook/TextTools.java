package cookbook;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Small, deterministic text helpers shared by retrieval and the hash embedder (same rules in every
 * language).
 */
public final class TextTools {
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");

    private TextTools() {}

    /** Lowercase, split on anything that is not an ASCII letter or digit, drop empty pieces. */
    public static List<String> tokenize(String text) {
        return Arrays.stream(NON_ALNUM.split(text.toLowerCase(Locale.ROOT)))
                .filter(t -> !t.isEmpty())
                .toList();
    }

    /** FNV-1a 32 over the UTF-8 bytes, as an unsigned value in a long. */
    public static long fnv1a32(String text) {
        int h = 0x811C9DC5;
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xFF);
            h *= 0x01000193;
        }
        return Integer.toUnsignedLong(h);
    }

    /** Half-up rounding to 4 decimals, identical in all languages. */
    public static double round4(double value) {
        return Math.floor(value * 10000 + 0.5) / 10000;
    }
}
