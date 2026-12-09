package takehome.p2;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

import takehome.p2.Trace.Hop;
import takehome.p2.Trace.HopRecord;

/**
 * First-pass checks on a trace, in the order a person would look: did a hop fail, did the model
 * get the context it needed, did retrieval return anything. These are cheap rules, not a verdict.
 * Whatever they flag is then tested with a replay.
 */
public final class Diagnosis {

    public record Finding(String code, String detail) { }

    private static final Pattern REFERS_TO_THE_PAST = Pattern.compile(
            "\\b(yesterday|earlier|last time|previously|before|we discussed|you said|you told me)\\b",
            Pattern.CASE_INSENSITIVE);

    private Diagnosis() { }

    public static List<Finding> explain(Trace trace) {
        List<Finding> findings = new ArrayList<>();

        for (HopRecord hop : trace.hops()) {
            if (hop.error() != null) {
                findings.add(new Finding("HOP_FAILED", hop.hop() + " " + hop.name() + ": " + hop.error()));
            }
        }

        String message = trace.first(Hop.SERVER).map(h -> h.input().get(0)).orElse("");
        boolean historyReachedModel = trace.first(Hop.LLM_CALL)
                .map(h -> h.input().stream().anyMatch(line -> line.startsWith("history: ")))
                .orElse(false);
        if (REFERS_TO_THE_PAST.matcher(message).find() && !historyReachedModel) {
            String why = trace.first(Hop.MEMORY_READ).isEmpty()
                    ? "the request never read session history"
                    : "session history was read but came back empty";
            findings.add(new Finding("NO_HISTORY_SENT", "the user refers to an earlier conversation, and " + why));
        }

        trace.first(Hop.RETRIEVAL).filter(h -> h.error() == null && h.output().isEmpty())
                .ifPresent(h -> findings.add(new Finding("RETRIEVAL_EMPTY", "retrieval returned no chunks")));

        return findings;
    }

    /** Which deployed versions differ between a good request and a bad one. */
    public static List<String> versionsChanged(Trace good, Trace bad) {
        Map<String, String> a = good.header().versions();
        Map<String, String> b = bad.header().versions();
        TreeSet<String> keys = new TreeSet<>(a.keySet());
        keys.addAll(b.keySet());
        List<String> changed = new ArrayList<>();
        for (String key : keys) {
            if (!String.valueOf(a.get(key)).equals(String.valueOf(b.get(key)))) {
                changed.add(key + ": " + a.get(key) + " -> " + b.get(key));
            }
        }
        return changed;
    }
}
