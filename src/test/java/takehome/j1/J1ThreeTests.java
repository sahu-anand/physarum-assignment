package takehome.j1;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import takehome.e1.FakeTaskPlatform;
import takehome.e1.GraphMeta.Gate;
import takehome.e1.GraphNode;
import takehome.e1.GraphService;
import takehome.e1.GraphService.SubmitRequest;
import takehome.e1.GraphService.SubmitResult;
import takehome.e1.InMemoryOrchestrationStore;
import takehome.e1.NodeRow;
import takehome.e1.NodeStatus;
import takehome.e1.TaskPlatform.TaskStatus;
import takehome.testing.MutableClock;

/**
 * J1: "Write the three tests you would ask for before trusting it."
 *
 * <p>These are the three, written against the E1 implementation ({@link GraphService}).
 * {@link J1NaiveSchedulerTest} runs the same scenarios against the AI tool's answer and shows
 * where each one breaks.
 *
 * <ol>
 *   <li>A dependent task is started exactly once, under concurrency and across a crash.</li>
 *   <li>"Finished" is defined: the gate is explicit and the dependent starts from the right branch.</li>
 *   <li>Bad graphs are rejected at submit, and a pass costs what is pending, not what is history.</li>
 * </ol>
 */
class J1ThreeTests {

    private static final Duration LEASE = Duration.ofMinutes(5);

    private InMemoryOrchestrationStore store;
    private FakeTaskPlatform platform;
    private MutableClock clock;
    private GraphService service;

    @BeforeEach
    void setUp() {
        store = new InMemoryOrchestrationStore();
        platform = new FakeTaskPlatform();
        clock = new MutableClock("2026-12-09T10:00:00Z");
        service = new GraphService(store, platform, clock, LEASE);
    }

    private SubmitResult submit(String key, GraphNode... nodes) {
        return service.submit(new SubmitRequest("user-1", "owner/repo", "main", key, Gate.PR_OPENED, List.of(nodes)));
    }

    private SubmitResult submitAThenB(String key) {
        return submit(key, GraphNode.of("a", "add the column"), GraphNode.of("b", "use the column", "a"));
    }

    private NodeRow row(String graphId, String nodeId) {
        return store.rows(graphId).stream().filter(r -> r.nodeId().equals(nodeId)).findFirst().orElseThrow();
    }

    // ------------------------------------------------------------------ Test 1: exactly-once start

    @Test
    void test1_manyConcurrentReleasersStartTheDependentExactlyOnce() throws Exception {
        String g = submitAThenB("k1").graphId();
        // Make the idempotency lookup as weak as an eventually consistent index read, so that the
        // conditional claim is the only thing standing between the workers and a duplicate.
        platform.useStaleIdempotencyRead();
        store.transition(g, "a", EnumSet.of(NodeStatus.RELEASED),
                r -> r.withBranch("agent/a").withStatus(NodeStatus.SUCCEEDED));

        int workers = 32;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(workers);
        for (int i = 0; i < workers; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    service.sweep(); // the scheduled pass, overlapping itself 32 times
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        pool.shutdownNow();

        assertEquals(2, platform.tasksCreated(), "task A plus exactly one task B");
    }

    @Test
    void test1_crashBetweenClaimAndCreateStillEndsWithExactlyOneTask() {
        String g = submitAThenB("k1").graphId();
        platform.crashOnceBeforeCreate();

        assertThrows(IllegalStateException.class,
                () -> service.onTaskTerminal(platform.succeed(platform.taskIdFor("a"))));
        assertEquals(NodeStatus.RELEASING, row(g, "b").status());

        service.sweep(); // too early: the claim's lease has not run out
        assertEquals(1, platform.tasksCreated());

        clock.advance(LEASE.plusSeconds(1));
        service.sweep();
        service.sweep();

        assertEquals(2, platform.tasksCreated());
        assertEquals(NodeStatus.RELEASED, row(g, "b").status());
    }

    // ------------------------------------------------------------------ Test 2: gate and base branch

    @Test
    void test2_completedWithAFailedBuildDoesNotStartTheDependent() {
        String g = submitAThenB("k1").graphId();

        service.onTaskTerminal(platform.finish(platform.taskIdFor("a"), TaskStatus.COMPLETED, false));

        assertEquals(1, platform.tasksCreated());
        assertEquals(NodeStatus.SKIPPED, row(g, "b").status());
    }

    @Test
    void test2_failedOrCancelledPredecessorSkipsTheDependentWithAReasonInOnePass() {
        String failed = submitAThenB("k-failed").graphId();
        service.onTaskTerminal(platform.finish("task-1", TaskStatus.FAILED, null));
        String cancelled = submitAThenB("k-cancelled").graphId();
        service.onTaskTerminal(platform.finish("task-2", TaskStatus.CANCELLED, null));

        for (String g : List.of(failed, cancelled)) {
            assertEquals(NodeStatus.SKIPPED, row(g, "b").status());
            assertNotNull(row(g, "b").reason(), "the user must be able to see why B never ran");
        }
        assertEquals(2, platform.tasksCreated(), "only the two A tasks");
    }

    @Test
    void test2_dependentIsStartedFromThePredecessorsBranch() {
        submitAThenB("k1");

        service.onTaskTerminal(platform.succeed(platform.taskIdFor("a")));

        assertEquals("agent/a", platform.requestFor("b").baseBranch());
    }

    @Test
    void test2_underTheMergedGateAnOpenPrIsNotEnough() {
        service.submit(new SubmitRequest("user-1", "owner/repo", "main", "k1", Gate.MERGED,
                List.of(GraphNode.of("a", "migration"), GraphNode.of("b", "needs the migration", "a"))));
        String taskA = platform.taskIdFor("a");

        service.onTaskTerminal(platform.succeed(taskA));
        assertEquals(1, platform.tasksCreated(), "PR open is not merged");

        service.onPrMerged(taskA);
        assertEquals("main", platform.requestFor("b").baseBranch());
    }

    // ------------------------------------------------------------------ Test 3: validation and scale

    @Test
    void test3_cycleAndUnknownIdAreRejectedAtSubmitWithNothingStarted() {
        SubmitResult cycle = submit("k1", GraphNode.of("a", "x", "b"), GraphNode.of("b", "y", "a"));
        SubmitResult unknown = submit("k2", GraphNode.of("b", "y", "does-not-exist"));

        assertFalse(cycle.accepted());
        assertFalse(unknown.accepted());
        assertEquals(0, platform.tasksCreated());
        assertTrue(store.graphsWithOpenWork().isEmpty());
    }

    @Test
    void test3_aPassReadsPendingWorkNotHistory() {
        int finished = 20_000;
        for (int i = 0; i < finished; i++) {
            submit("old-" + i, GraphNode.of("only", "x"));
            service.onTaskTerminal(platform.succeed("task-" + (i + 1)));
        }
        GraphNode[] pending = new GraphNode[11];
        pending[0] = GraphNode.of("blocker", "x");
        for (int i = 0; i < 10; i++) {
            pending[i + 1] = GraphNode.of("waiting-" + i, "x", "blocker");
        }
        submit("pending", pending);

        long before = store.rowsRead();
        service.sweep();
        long sweepRead = store.rowsRead() - before;

        before = store.rowsRead();
        service.onTaskTerminal(platform.succeed(platform.taskIdFor("blocker")));
        long eventRead = store.rowsRead() - before;

        assertTrue(sweepRead <= 50, "the backstop read " + sweepRead + " rows with " + finished + " finished graphs");
        assertTrue(eventRead <= 300, "one completion event read " + eventRead + " rows");
        assertEquals(finished + 11, platform.tasksCreated(), "all ten waiting tasks were started by the event");
    }
}
