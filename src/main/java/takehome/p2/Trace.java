package takehome.p2;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Everything recorded about one request: a header plus one record per hop, all under one trace id.
 */
public record Trace(Header header, List<HopRecord> hops) {

    public enum Hop { SERVER, MEMORY_READ, RETRIEVAL, LLM_CALL, TOOL_CALL, MEMORY_WRITE }

    /**
     * @param versions what was deployed when the request ran (prompt version, model id, image tag).
     *                 Without these a replay cannot tell "the code changed" from "the model changed".
     * @param replayOf set on a replay: the trace id it re-runs. Replays are kept out of normal search.
     */
    public record Header(String traceId, String userId, String sessionId, Instant startedAt,
                         Map<String, String> versions, String replayOf) {
        public boolean replay() {
            return replayOf != null;
        }
    }

    /**
     * One hop. {@code input} is what the hop was given and {@code output} what it returned, already
     * redacted. They are kept as lists of lines so a replay can feed them back in without parsing.
     */
    public record HopRecord(String traceId, int seq, Hop hop, String name, Instant startedAt, long durationMs,
                            Map<String, String> attributes, List<String> input, List<String> output, String error) { }

    public List<HopRecord> hops(Hop kind) {
        return hops.stream().filter(h -> h.hop() == kind).toList();
    }

    public Optional<HopRecord> first(Hop kind) {
        return hops.stream().filter(h -> h.hop() == kind).findFirst();
    }

    /** The answer the user received: the output of the outermost hop. */
    public String answer() {
        return first(Hop.SERVER).map(h -> String.join("\n", h.output())).orElse("");
    }
}
