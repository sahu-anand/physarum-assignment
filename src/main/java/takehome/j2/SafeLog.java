package takehome.j2;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Logging that cannot leak a credential by accident.
 *
 * <p>Two layers. First an allow-list: only named fields are written, so "log the request" cannot
 * include headers or a body, because those fields do not exist here. Second a redaction pass over
 * every value, in case a secret arrives inside an allowed field.
 */
public final class SafeLog {

    private static final Set<String> ALLOWED = Set.of(
            "request_id", "user_id", "customer_id", "invoice_id", "method", "path",
            "status", "duration_ms", "error", "reason");

    private static final Pattern BEARER = Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern KEY_LIKE = Pattern.compile("\\b(sk|pk|key|tok|token)[_-][A-Za-z0-9_-]{8,}\\b");

    private final List<String> lines = Collections.synchronizedList(new ArrayList<>());

    public void event(String name, Map<String, String> fields) {
        TreeMap<String, String> kept = new TreeMap<>();
        fields.forEach((key, value) -> {
            if (ALLOWED.contains(key) && value != null) {
                kept.put(key, redact(value));
            }
        });
        lines.add(name + " " + kept);
    }

    static String redact(String value) {
        String out = BEARER.matcher(value).replaceAll("[redacted]");
        return KEY_LIKE.matcher(out).replaceAll("[redacted]");
    }

    /** In production these go to the log pipeline. Kept in memory here so tests can read them. */
    public List<String> lines() {
        synchronized (lines) {
            return List.copyOf(lines);
        }
    }
}
