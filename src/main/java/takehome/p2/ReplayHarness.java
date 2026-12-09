package takehome.p2;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import takehome.p2.ChatPipeline.Config;
import takehome.p2.Ports.LlmGateway;
import takehome.p2.Ports.LlmReply;
import takehome.p2.Ports.MemoryGateway;
import takehome.p2.Ports.Retriever;
import takehome.p2.Ports.Tool;
import takehome.p2.Trace.Hop;
import takehome.p2.Trace.HopRecord;

/**
 * Re-runs a recorded request to find out why its answer was wrong, without doing anything to the
 * outside world a second time.
 *
 * <p>The rules:
 * <ul>
 *   <li>Inputs come from the trace: the message, the history that was read, the chunks that were
 *       retrieved. Nothing is fetched again, so today's data cannot leak into yesterday's request.</li>
 *   <li>Versions are frozen to what the trace header recorded.</li>
 *   <li>The model is either the recording (to reproduce) or a live model (to test a fix).</li>
 *   <li>Tools never run again. A recorded result is returned in place of the call. A tool the
 *       recording does not cover is not called either; the model gets a "suppressed" marker.</li>
 *   <li>History is not written. The replay gets its own trace, linked to the original and left out
 *       of normal search and metrics.</li>
 * </ul>
 */
public final class ReplayHarness {

    public enum Mode {
        /** Feed back the recorded model replies. Answers "can we reproduce it?". */
        RECORDED_MODEL,
        /** Call a real model on the recorded inputs. Answers "does this change fix it?". */
        LIVE_MODEL
    }

    public static final String SUPPRESSED = "[replay: tool call suppressed]";

    public record Result(String replayTraceId, String originalAnswer, String replayAnswer,
                         boolean sameModelInput, List<String> differences) {
        public boolean reproduced() {
            return differences.isEmpty();
        }
    }

    private final TraceStore store;
    private final Clock clock;
    private final Redactor redactor;

    public ReplayHarness(TraceStore store, Clock clock, Redactor redactor) {
        this.store = store;
        this.clock = clock;
        this.redactor = redactor;
    }

    public Result replay(String traceId, Mode mode, LlmGateway liveModel) {
        return replay(traceId, mode, liveModel, null);
    }

    /**
     * @param historyOverride if not null, use this as the session history instead of what the trace
     *                        recorded. This is how a suspected cause ("no history was sent") is tested.
     */
    public Result replay(String traceId, Mode mode, LlmGateway liveModel, List<String> historyOverride) {
        Trace original = store.get(traceId)
                .orElseThrow(() -> new IllegalArgumentException("no trace " + traceId));
        if (original.header().replay()) {
            throw new IllegalArgumentException("refusing to replay a replay; use the original trace");
        }
        String message = original.first(Hop.SERVER).orElseThrow().input().get(0);

        MemoryGateway memory = null;
        if (historyOverride != null) {
            memory = new FrozenMemory(historyOverride);
        } else if (original.first(Hop.MEMORY_READ).isPresent()) {
            memory = new FrozenMemory(original.first(Hop.MEMORY_READ).get().output());
        }
        Retriever retriever = original.first(Hop.RETRIEVAL)
                .<Retriever>map(hop -> query -> hop.output())
                .orElse(null);

        Map<String, String> v = original.header().versions();
        Config frozen = new Config(v.get("model"), v.get("prompt_version"), v.get("image"));
        LlmGateway model = mode == Mode.RECORDED_MODEL ? new RecordedModel(original.hops(Hop.LLM_CALL)) : liveModel;

        ChatPipeline pipeline = new ChatPipeline(store, clock, redactor, frozen, model, memory, retriever,
                recordedTools(original));
        ChatPipeline.Answer replayed = pipeline.run(original.header().userId(), original.header().sessionId(),
                message, null, traceId);

        Trace replay = store.get(replayed.traceId()).orElseThrow();
        List<String> originalInput = original.first(Hop.LLM_CALL).map(HopRecord::input).orElse(List.of());
        List<String> replayInput = replay.first(Hop.LLM_CALL).map(HopRecord::input).orElse(List.of());
        boolean sameInput = originalInput.equals(replayInput);

        List<String> differences = new ArrayList<>();
        if (!sameInput) {
            differences.add("model input differs");
        }
        if (!original.answer().equals(replay.answer())) {
            differences.add("answer differs");
        }
        return new Result(replayed.traceId(), original.answer(), replay.answer(), sameInput, differences);
    }

    /** One stub per tool the original request called, each returning its recorded results in order. */
    private static List<Tool> recordedTools(Trace original) {
        Map<String, Deque<String>> resultsByTool = new HashMap<>();
        Map<String, Boolean> sideEffects = new HashMap<>();
        for (HopRecord call : original.hops(Hop.TOOL_CALL)) {
            resultsByTool.computeIfAbsent(call.name(), n -> new ArrayDeque<>())
                    .add(call.output().isEmpty() ? "" : call.output().get(0));
            sideEffects.put(call.name(), Boolean.parseBoolean(call.attributes().get("side_effects")));
        }
        List<Tool> stubs = new ArrayList<>();
        resultsByTool.forEach((name, results) -> stubs.add(new Tool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public boolean hasSideEffects() {
                return sideEffects.get(name);
            }

            @Override
            public String call(String args) {
                String recorded = results.poll();
                return recorded != null ? recorded : SUPPRESSED;
            }
        }));
        return stubs;
    }

    /** Returns the recorded history and swallows writes. */
    private record FrozenMemory(List<String> history) implements MemoryGateway {
        @Override
        public List<String> history(String userId, String sessionId) {
            return history;
        }

        @Override
        public void append(String userId, String sessionId, String userMessage, String answer) {
            // A replay must not add turns to the user's real session.
        }
    }

    /** Plays back the recorded model replies in the order they happened. */
    private static final class RecordedModel implements LlmGateway {
        private final Deque<HopRecord> calls;

        RecordedModel(List<HopRecord> calls) {
            this.calls = new ArrayDeque<>(calls);
        }

        @Override
        public LlmReply complete(String model, List<String> messages) {
            HopRecord next = calls.poll();
            if (next == null) {
                throw new IllegalStateException("the recording has no more model replies; the replay diverged");
            }
            List<String> out = next.output();
            return ChatPipeline.TOOL.equals(out.get(0))
                    ? LlmReply.callTool(out.get(1), out.get(2))
                    : LlmReply.answer(out.get(1));
        }
    }
}
