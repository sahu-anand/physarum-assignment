package takehome.p2;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Removes personal data from text before it is written to a trace. A trace is read by more people
 * than the original chat, and is kept longer, so it must not become a second copy of user data.
 *
 * <p>This is a simple pattern-based version: email addresses and long digit runs (card, account
 * and phone numbers). The trade-off is that a replay runs on the redacted text, not the original.
 */
public final class Redactor {

    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern LONG_NUMBER = Pattern.compile("(?<![A-Za-z0-9])\\d(?:[ -]?\\d){8,18}(?![A-Za-z0-9])");

    public String redact(String text) {
        if (text == null) {
            return null;
        }
        String out = EMAIL.matcher(text).replaceAll("[email]");
        return LONG_NUMBER.matcher(out).replaceAll("[number]");
    }

    public List<String> redact(List<String> lines) {
        return lines.stream().map(this::redact).toList();
    }
}
