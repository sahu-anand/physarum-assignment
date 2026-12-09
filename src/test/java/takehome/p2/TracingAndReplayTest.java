package takehome.p2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import takehome.p2.ChatPipeline.Answer;
import takehome.p2.ChatPipeline.Config;
import takehome.p2.Diagnosis.Finding;
import takehome.p2.Ports.LlmGateway;
import takehome.p2.Ports.LlmReply;
import takehome.p2.Ports.MemoryGateway;
import takehome.p2.Ports.Retriever;
import takehome.p2.Ports.Tool;
import takehome.p2.ReplayHarness.Mode;
import takehome.p2.Trace.Hop;
import takehome.p2.Trace.HopRecord;

class TracingAndReplayTest {

    static final class TestClock extends Clock {
        Instant now = Instant.parse("2026-12-08T09:40:00Z"); // 3:10 pm IST

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** A stand-in model with fixed behaviour, so the tests are repeatable. */
    static final class ScriptedModel implements LlmGateway {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public LlmReply complete(String model, List<String> messages) {
            calls.incrementAndGet();
            String user = messages.stream().filter(m -> m.startsWith("user: ")).findFirst().orElse("");
            boolean toolDone = messages.stream().anyMatch(m -> m.startsWith("tool_result: "));
            if (user.contains("email me") && !toolDone) {
                return LlmReply.callTool("send_email", "to=user subject=summary");
            }
            if (toolDone) {
                return LlmReply.answer("Done, I have emailed it.");
            }
            List<String> history = messages.stream().filter(m -> m.startsWith("history: ")).toList();
            if (history.isEmpty()) {
                return LlmReply.answer("I do not have a record of an earlier conversation.");
            }
            return LlmReply.answer("Yesterday we covered: " + history.get(0).substring("history: ".length()));
        }
    }

    static final class FakeMemory implements MemoryGateway {
        final List<String> stored = new ArrayList<>(List.of("refund policy for order 4411"));
        int writes;

        @Override
        public List<String> history(String userId, String sessionId) {
            return List.copyOf(stored);
        }

        @Override
        public void append(String userId, String sessionId, String userMessage, String answer) {
            writes++;
        }
    }

    static final class EmailTool implements Tool {
        int sent;

        @Override
        public String name() {
            return "send_email";
        }

        @Override
        public boolean hasSideEffects() {
            return true;
        }

        @Override
        public String call(String args) {
            sent++;
            return "queued message 1";
        }
    }

    private static final Config V1 = new Config("model-v1", "prompt-v3", "chat:1.4.0");
    private static final String QUESTION = "Summarise what we discussed yesterday";

    private TraceStore.InMemory store;
    private TestClock clock;
    private Redactor redactor;
    private ScriptedModel model;
    private FakeMemory memory;
    private EmailTool email;
    private Retriever retriever;

    @BeforeEach
    void setUp() {
        store = new TraceStore.InMemory();
        clock = new TestClock();
        redactor = new Redactor();
        model = new ScriptedModel();
        memory = new FakeMemory();
        email = new EmailTool();
        retriever = query -> List.of("kb-7 0.82 Refunds are issued within five working days");
    }

    /** The chat agent as the platform ships it today: no memory gateway call. */
    private ChatPipeline pipelineWithoutMemory() {
        return new ChatPipeline(store, clock, redactor, V1, model, null, retriever, List.of(email));
    }

    private ChatPipeline pipelineWithMemory() {
        return new ChatPipeline(store, clock, redactor, V1, model, memory, retriever, List.of(email));
    }

    // ------------------------------------------------------------------ tracing

    @Test
    void everyHopOfOneRequestCarriesTheSameTraceIdInOrder() {
        Answer answer = pipelineWithMemory().handle("user-1", "s-1", QUESTION);

        Trace trace = store.get(answer.traceId()).orElseThrow();
        assertEquals(List.of(Hop.SERVER, Hop.MEMORY_READ, Hop.RETRIEVAL, Hop.LLM_CALL, Hop.MEMORY_WRITE),
                trace.hops().stream().map(HopRecord::hop).toList());
        assertTrue(trace.hops().stream().allMatch(h -> h.traceId().equals(answer.traceId())));
        assertEquals("prompt-v3", trace.header().versions().get("prompt_version"));
        assertEquals("model-v1", trace.first(Hop.LLM_CALL).orElseThrow().attributes().get("model"));
    }

    @Test
    void theTraceShowsExactlyWhatWasSentToTheModel() {
        Answer answer = pipelineWithMemory().handle("user-1", "s-1", QUESTION);

        List<String> sent = store.get(answer.traceId()).orElseThrow().first(Hop.LLM_CALL).orElseThrow().input();
        assertEquals(List.of(
                "system: prompt prompt-v3",
                "history: refund policy for order 4411",
                "context: kb-7 0.82 Refunds are issued within five working days",
                "user: " + QUESTION), sent);
    }

    @Test
    void callerSuppliedTraceIdIsKeptSoTheEdgeAndTheAgentShareOneId() {
        Answer answer = pipelineWithMemory().run("user-1", "s-1", QUESTION, "trace-from-load-balancer", null);

        assertEquals("trace-from-load-balancer", answer.traceId());
    }

    @Test
    void aFailingHopIsRecordedWithItsError() {
        Retriever broken = query -> {
            throw new IllegalStateException("retrieval gateway timed out");
        };
        ChatPipeline pipeline = new ChatPipeline(store, clock, redactor, V1, model, memory, broken, List.of());

        assertThrows(IllegalStateException.class, () -> pipeline.handle("user-1", "s-1", QUESTION));

        Trace trace = store.get(store.find("user-1", clock.now, clock.now).get(0).traceId()).orElseThrow();
        List<Finding> findings = Diagnosis.explain(trace);
        assertTrue(findings.stream().anyMatch(f -> f.code().equals("HOP_FAILED") && f.detail().contains("timed out")));
    }

    @Test
    void personalDataIsRemovedBeforeItIsStored() {
        Answer answer = pipelineWithMemory().handle("user-1", "s-1",
                "My card 4111 1111 1111 1111 was charged twice, mail me at asha@example.com");

        String stored = store.get(answer.traceId()).orElseThrow().hops().toString();
        assertFalse(stored.contains("4111"));
        assertFalse(stored.contains("asha@example.com"));
        assertTrue(stored.contains("[number]") && stored.contains("[email]"));
    }

    // ------------------------------------------------------------------ "the answer at 3:10 pm yesterday was wrong"

    @Test
    void supportCanFindTheRequestFromUserAndTime() {
        ChatPipeline pipeline = pipelineWithoutMemory();
        pipeline.handle("user-1", "s-1", "hello");
        clock.now = clock.now.plus(Duration.ofMinutes(30));
        Answer theOne = pipeline.handle("user-1", "s-1", QUESTION);
        pipeline.handle("user-2", "s-9", "someone else at the same minute");
        clock.now = clock.now.plus(Duration.ofHours(2));
        pipeline.handle("user-1", "s-1", "much later");

        Instant reported = Instant.parse("2026-12-08T10:10:00Z");
        List<Trace.Header> found = store.find("user-1", reported.minus(Duration.ofMinutes(5)), reported.plus(Duration.ofMinutes(5)));

        assertEquals(1, found.size());
        assertEquals(theOne.traceId(), found.get(0).traceId());
    }

    @Test
    void diagnosisPointsAtMissingHistoryWhenTheAgentNeverReadMemory() {
        Answer answer = pipelineWithoutMemory().handle("user-1", "s-1", QUESTION);

        Trace trace = store.get(answer.traceId()).orElseThrow();
        List<Finding> findings = Diagnosis.explain(trace);

        assertEquals("I do not have a record of an earlier conversation.", answer.text());
        assertTrue(trace.first(Hop.MEMORY_READ).isEmpty(), "this agent has no memory hop at all");
        assertEquals("NO_HISTORY_SENT", findings.get(0).code());
        assertTrue(findings.get(0).detail().contains("never read session history"));
    }

    @Test
    void diagnosisIsQuietWhenHistoryReachedTheModel() {
        Answer answer = pipelineWithMemory().handle("user-1", "s-1", QUESTION);

        assertTrue(Diagnosis.explain(store.get(answer.traceId()).orElseThrow()).isEmpty());
    }

    @Test
    void versionDiffBetweenAGoodAndABadRequestNamesWhatChanged() {
        Answer good = pipelineWithMemory().handle("user-1", "s-1", QUESTION);
        ChatPipeline newer = new ChatPipeline(store, clock, redactor, new Config("model-v1", "prompt-v4", "chat:1.5.0"),
                model, memory, retriever, List.of());
        Answer bad = newer.handle("user-1", "s-1", QUESTION);

        List<String> changed = Diagnosis.versionsChanged(store.get(good.traceId()).orElseThrow(),
                store.get(bad.traceId()).orElseThrow());

        assertEquals(List.of("image: chat:1.4.0 -> chat:1.5.0", "prompt_version: prompt-v3 -> prompt-v4"), changed);
    }

    // ------------------------------------------------------------------ replay

    @Test
    void replayWithTheRecordedModelReproducesTheAnswerWithoutCallingAnything() {
        Answer original = pipelineWithMemory().handle("user-1", "s-1", QUESTION);
        int modelCalls = model.calls.get();
        int memoryWrites = memory.writes;
        memory.stored.set(0, "something that changed since yesterday");

        var harness = new ReplayHarness(store, clock, redactor);
        var result = harness.replay(original.traceId(), Mode.RECORDED_MODEL, null);

        assertTrue(result.reproduced(), result.differences().toString());
        assertEquals(original.text(), result.replayAnswer());
        assertTrue(result.sameModelInput(), "the replay used yesterday's history, not today's");
        assertEquals(modelCalls, model.calls.get(), "the live model was not called");
        assertEquals(memoryWrites, memory.writes, "the replay did not write to the user's session");
    }

    @Test
    void replayNeverRepeatsASideEffect() {
        Answer original = pipelineWithMemory().handle("user-1", "s-1", "Please email me the summary");
        assertEquals(1, email.sent);

        var harness = new ReplayHarness(store, clock, redactor);
        var recorded = harness.replay(original.traceId(), Mode.RECORDED_MODEL, null);
        var live = harness.replay(original.traceId(), Mode.LIVE_MODEL, model);

        assertEquals(1, email.sent, "no second email, in either mode");
        assertEquals("Done, I have emailed it.", recorded.replayAnswer());
        assertEquals("Done, I have emailed it.", live.replayAnswer());
        Trace replay = store.get(live.replayTraceId()).orElseThrow();
        assertEquals(List.of("queued message 1"), replay.first(Hop.TOOL_CALL).orElseThrow().output());
    }

    @Test
    void replayIsLinkedToTheOriginalAndHiddenFromNormalSearch() {
        Answer original = pipelineWithMemory().handle("user-1", "s-1", QUESTION);
        var harness = new ReplayHarness(store, clock, redactor);

        var result = harness.replay(original.traceId(), Mode.RECORDED_MODEL, null);

        Trace replay = store.get(result.replayTraceId()).orElseThrow();
        assertNotEquals(original.traceId(), replay.header().traceId());
        assertEquals(original.traceId(), replay.header().replayOf());
        assertEquals(1, store.find("user-1", clock.now, clock.now).size(), "search still shows one real request");
        assertThrows(IllegalArgumentException.class,
                () -> harness.replay(result.replayTraceId(), Mode.RECORDED_MODEL, null));
    }

    @Test
    void replayWithHistoryAddedConfirmsTheSuspectedCause() {
        Answer bad = pipelineWithoutMemory().handle("user-1", "s-1", QUESTION);
        var harness = new ReplayHarness(store, clock, redactor);

        var reproduced = harness.replay(bad.traceId(), Mode.RECORDED_MODEL, null);
        var withHistory = harness.replay(bad.traceId(), Mode.LIVE_MODEL, model,
                List.of("refund policy for order 4411"));

        assertTrue(reproduced.reproduced(), "first prove the bad answer can be reproduced");
        assertFalse(withHistory.sameModelInput());
        assertEquals("Yesterday we covered: refund policy for order 4411", withHistory.replayAnswer());
        assertEquals(List.of("model input differs", "answer differs"), withHistory.differences());
    }

    @Test
    void replayUsesTheVersionsRecordedInTheTraceNotTheCurrentOnes() {
        Answer original = pipelineWithMemory().handle("user-1", "s-1", QUESTION);
        var harness = new ReplayHarness(store, clock, redactor);

        var result = harness.replay(original.traceId(), Mode.RECORDED_MODEL, null);

        Trace replay = store.get(result.replayTraceId()).orElseThrow();
        assertEquals(store.get(original.traceId()).orElseThrow().header().versions(), replay.header().versions());
    }
}
