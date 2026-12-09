package takehome.p2;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

import takehome.p2.Trace.Header;
import takehome.p2.Trace.Hop;
import takehome.p2.Trace.HopRecord;

/**
 * One per request. Created at the edge, then handed to every layer, so all hops carry the same
 * trace id. In the agentic platform this is what the request context would carry next to the
 * user's token ({@code core/middleware/request_context_middleware.py}).
 */
public final class Tracer {

    private final TraceStore store;
    private final Clock clock;
    private final Redactor redactor;
    private final Header header;
    private final AtomicInteger nextSeq = new AtomicInteger();

    private Tracer(TraceStore store, Clock clock, Redactor redactor, Header header) {
        this.store = store;
        this.clock = clock;
        this.redactor = redactor;
        this.header = header;
    }

    /**
     * @param incomingTraceId the id from the caller's trace header, if there was one; otherwise a new id is made
     * @param replayOf        null for a normal request
     */
    public static Tracer begin(TraceStore store, Clock clock, Redactor redactor, String incomingTraceId,
                               String userId, String sessionId, Map<String, String> versions, String replayOf) {
        String traceId = incomingTraceId != null ? incomingTraceId : UUID.randomUUID().toString();
        Header header = new Header(traceId, userId, sessionId, clock.instant(), Map.copyOf(versions), replayOf);
        store.start(header);
        return new Tracer(store, clock, redactor, header);
    }

    public String traceId() {
        return header.traceId();
    }

    public boolean replay() {
        return header.replay();
    }

    /**
     * Run one hop and record it, whether it returns or throws.
     *
     * @param render turns the hop's result into the lines stored as its output
     */
    public <T> T hop(Hop hop, String name, List<String> input, Map<String, String> attributes,
                     Supplier<T> body, Function<T, List<String>> render) {
        int seq = nextSeq.getAndIncrement(); // taken at the start, so an outer hop sorts before its inner hops
        Instant started = clock.instant();
        try {
            T result = body.get();
            write(seq, hop, name, started, attributes, input, render.apply(result), null);
            return result;
        } catch (RuntimeException e) {
            write(seq, hop, name, started, attributes, input, List.of(), e.getClass().getSimpleName() + ": " + e.getMessage());
            throw e;
        }
    }

    private void write(int seq, Hop hop, String name, Instant started, Map<String, String> attributes,
                       List<String> input, List<String> output, String error) {
        long ms = Duration.between(started, clock.instant()).toMillis();
        store.append(new HopRecord(header.traceId(), seq, hop, name, started, ms, Map.copyOf(attributes),
                redactor.redact(input), redactor.redact(output), redactor.redact(error)));
    }
}
