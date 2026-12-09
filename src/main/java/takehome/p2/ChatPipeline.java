package takehome.p2;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import takehome.p2.Ports.LlmGateway;
import takehome.p2.Ports.LlmReply;
import takehome.p2.Ports.MemoryGateway;
import takehome.p2.Ports.Retriever;
import takehome.p2.Ports.Tool;
import takehome.p2.Trace.Hop;

/**
 * A small chat agent with tracing on every hop: read history, retrieve, call the model, maybe call
 * one tool, write history. It is deliberately the same shape as the agentic platform's chat agent,
 * so the trace shows what that agent would need to record.
 *
 * <p>{@code memory} and {@code retriever} may be null. A null memory reproduces the platform's chat
 * agent as it is today: it never calls the memory gateway, so no history reaches the model.
 */
public final class ChatPipeline {

    /** What was deployed. Written into every trace header. */
    public record Config(String model, String promptVersion, String imageTag) {
        Map<String, String> asVersions() {
            return Map.of("model", model, "prompt_version", promptVersion, "image", imageTag);
        }
    }

    public record Answer(String traceId, String text) { }

    static final String ANSWER = "ANSWER";
    static final String TOOL = "TOOL";

    private final TraceStore store;
    private final Clock clock;
    private final Redactor redactor;
    private final Config config;
    private final LlmGateway llm;
    private final MemoryGateway memory;
    private final Retriever retriever;
    private final List<Tool> tools;

    public ChatPipeline(TraceStore store, Clock clock, Redactor redactor, Config config,
                        LlmGateway llm, MemoryGateway memory, Retriever retriever, List<Tool> tools) {
        this.store = store;
        this.clock = clock;
        this.redactor = redactor;
        this.config = config;
        this.llm = llm;
        this.memory = memory;
        this.retriever = retriever;
        this.tools = List.copyOf(tools);
    }

    public Answer handle(String userId, String sessionId, String message) {
        return run(userId, sessionId, message, null, null);
    }

    /**
     * @param incomingTraceId trace id from the caller, or null to start a new trace
     * @param replayOf        the trace being replayed, or null for a normal request
     */
    Answer run(String userId, String sessionId, String message, String incomingTraceId, String replayOf) {
        Tracer tracer = Tracer.begin(store, clock, redactor, incomingTraceId, userId, sessionId,
                config.asVersions(), replayOf);
        String text = tracer.hop(Hop.SERVER, "chat", List.of(message), Map.of("user_id", userId, "session_id", sessionId),
                () -> answer(tracer, userId, sessionId, message), List::of);
        return new Answer(tracer.traceId(), text);
    }

    private String answer(Tracer tracer, String userId, String sessionId, String message) {
        List<String> history = memory == null ? List.of()
                : tracer.hop(Hop.MEMORY_READ, "session history", List.of(sessionId), Map.of(),
                        () -> memory.history(userId, sessionId), lines -> lines);

        List<String> chunks = retriever == null ? List.of()
                : tracer.hop(Hop.RETRIEVAL, "knowledge base", List.of(message), Map.of(),
                        () -> retriever.search(message), lines -> lines);

        List<String> messages = new ArrayList<>();
        messages.add("system: prompt " + config.promptVersion());
        history.forEach(h -> messages.add("history: " + h));
        chunks.forEach(c -> messages.add("context: " + c));
        messages.add("user: " + message);

        LlmReply reply = callModel(tracer, messages);
        if (reply.wantsTool()) {
            String toolName = reply.toolName();
            String toolArgs = reply.toolArgs();
            Tool tool = tools.stream().filter(t -> t.name().equals(toolName)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("model asked for unknown tool " + toolName));
            String result = tracer.hop(Hop.TOOL_CALL, tool.name(), List.of(toolArgs),
                    Map.of("side_effects", String.valueOf(tool.hasSideEffects())),
                    () -> tool.call(toolArgs), List::of);
            messages.add("tool_result: " + result);
            reply = callModel(tracer, messages);
        }
        String text = reply.wantsTool() ? "I could not finish that request." : reply.text();

        if (memory != null) {
            tracer.hop(Hop.MEMORY_WRITE, "session history", List.of(message, text), Map.of(), () -> {
                memory.append(userId, sessionId, message, text);
                return true;
            }, done -> List.of());
        }
        return text;
    }

    private LlmReply callModel(Tracer tracer, List<String> messages) {
        return tracer.hop(Hop.LLM_CALL, config.model(), List.copyOf(messages),
                Map.of("model", config.model(), "prompt_version", config.promptVersion()),
                () -> llm.complete(config.model(), List.copyOf(messages)),
                r -> r.wantsTool() ? List.of(TOOL, r.toolName(), r.toolArgs()) : List.of(ANSWER, r.text()));
    }
}
