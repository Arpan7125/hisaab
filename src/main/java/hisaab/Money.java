package hisaab;

import java.util.regex.Pattern;

/** Rupees as text, paise as whole numbers. Nothing here ever becomes a floating-point number. */
public final class Money {
    /** One crore rupees, the most a single payment can move. */
    public static final long MOST = 1_00_00_000_00L;
    private static final Pattern AMOUNT = Pattern.compile("(0|[1-9][0-9]{0,8})(?:\\.([0-9]{2}))?");

    private Money() {
    }

    /** Reads "12" or "12.50". Anything else, such as "12.5", "1,200" or "-3", is refused instead of guessed at. */
    public static long paise(String rupees) {
        var m = AMOUNT.matcher(rupees == null ? "" : rupees);
        if (!m.matches()) {
            throw new Invalid("An amount looks like \"12\" or \"12.50\".");
        }
        long paise = Long.parseLong(m.group(1)) * 100 + (m.group(2) == null ? 0 : Long.parseLong(m.group(2)));
        if (paise > MOST) {
            throw new Invalid("The most a payment can move is " + text(MOST) + ".");
        }
        return paise;
    }

    public static String text(long paise) {
        long size = Math.abs(paise);
        return "%s%d.%02d".formatted(paise < 0 ? "-" : "", size / 100, size % 100);
    }
}
