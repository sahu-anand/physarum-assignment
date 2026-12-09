package takehome.e1;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import takehome.e1.GraphMeta.Gate;
import takehome.e1.GraphService.SubmitRequest;
import takehome.e1.GraphService.SubmitResult;
import takehome.e1.TaskPlatform.TaskStatus;

class GraphServiceTest {

    private static final String OWNER = "user-1";
    private static final Duration LEASE = Duration.ofMinutes(5);

    /** A clock the test can move. */
    static final class TestClock extends Clock {
        volatile Instant now = Instant.parse("2026-12-09T10:00:00Z");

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

        void advance(Duration by) {
            now = now.plus(by);
        }
    }

    private TestClock clock;

    private InMemoryOrchestrationStore store;
    private FakeTaskPlatform platform;
    private GraphService service;

    @BeforeEach
    void setUp() {
        store = new InMemoryOrchestrationStore();
        platform = new FakeTaskPlatform();
        clock = new TestClock();
        service = new GraphService(store, platform, clock, LEASE);
    }

    private SubmitResult submit(String key, Gate gate, GraphNode... nodes) {
        return service.submit(new SubmitRequest(OWNER, "owner/repo", "main", key, gate, List.of(nodes)));
    }

    private SubmitResult submitChain(String key) {
        return submit(key, Gate.PR_OPENED,
                GraphNode.of("a", "add the column"),
                GraphNode.of("b", "add the endpoint that uses the column", "a"));
    }

    private Map<String, NodeStatus> statuses(String graphId) {
        return store.rows(graphId).stream().collect(Collectors.toMap(NodeRow::nodeId, NodeRow::status));
    }

    private NodeRow row(String graphId, String nodeId) {
        return store.rows(graphId).stream().filter(r -> r.nodeId().equals(nodeId)).findFirst().orElseThrow();
    }

    // ------------------------------------------------------------------ the happy path

    @Test
    void bStartsOnlyAfterASucceedsAndStartsFromAsBranch() {
        String g = submitChain("k1").graphId();

        assertEquals(1, platform.tasksCreated(), "only A may start at submit");
        assertEquals("main", platform.requestFor("a").baseBranch());
        assertEquals(NodeStatus.BLOCKED, statuses(g).get("b"));

        service.onTaskTerminal(platform.succeed(platform.taskIdFor("a")));

        assertEquals(2, platform.tasksCreated());
        assertEquals("agent/a", platform.requestFor("b").baseBranch(), "B must be stacked on A's branch");
        assertTrue(platform.requestFor("b").mergeBranches().isEmpty());
        assertEquals(NodeStatus.RELEASED, statuses(g).get("b"));
    }

    @Test
    void diamondWaitsForBothParentsThenMergesTheirBranches() {
        String g = submit("k1", Gate.PR_OPENED,
                GraphNode.of("a", "column"),
                GraphNode.of("b", "endpoint", "a"),
                GraphNode.of("c", "ui", "a"),
                GraphNode.of("d", "docs", "b", "c")).graphId();

        service.onTaskTerminal(platform.succeed(platform.taskIdFor("a")));
        service.onTaskTerminal(platform.succeed(platform.taskIdFor("b")));
        assertEquals(NodeStatus.BLOCKED, statuses(g).get("d"), "D must wait for C as well");

        service.onTaskTerminal(platform.succeed(platform.taskIdFor("c")));

        var d = platform.requestFor("d");
        assertEquals("main", d.baseBranch());
        assertEquals(List.of("agent/b", "agent/c"), d.mergeBranches());
    }

    // ------------------------------------------------------------------ what "finished" means

    @Test
    void completedTaskWithAFailedBuildDoesNotReleaseDependents() {
        String g = submitChain("k1").graphId();

        service.onTaskTerminal(platform.finish(platform.taskIdFor("a"), TaskStatus.COMPLETED, false));

        assertEquals(1, platform.tasksCreated(), "B must not start on a broken build");
        assertEquals(NodeStatus.FAILED, statuses(g).get("a"));
        assertEquals(NodeStatus.SKIPPED, statuses(g).get("b"));
        assertNotNull(row(g, "b").reason());
    }

    @Test
    void completedTaskThatRanNoBuildCountsAsSuccess() {
        submitChain("k1");

        service.onTaskTerminal(platform.finish(platform.taskIdFor("a"), TaskStatus.COMPLETED, null));

        assertEquals(2, platform.tasksCreated());
    }

    @Test
    void mergedGateHoldsBUntilAsPrIsMergedAndStartsBFromTheDefaultBranch() {
        String g = submit("k1", Gate.MERGED,
                GraphNode.of("a", "schema migration"),
                GraphNode.of("b", "code that needs the migration", "a")).graphId();
        String taskA = platform.taskIdFor("a");

        service.onTaskTerminal(platform.succeed(taskA));
        assertEquals(1, platform.tasksCreated(), "PR opened is not enough under the MERGED gate");
        assertEquals(NodeStatus.RELEASED, statuses(g).get("a"));

        service.onPrMerged(taskA);

        assertEquals(2, platform.tasksCreated());
        assertEquals("main", platform.requestFor("b").baseBranch());
    }

    // ------------------------------------------------------------------ failure cases

    @Test
    void failureSkipsEveryTransitiveDependentButNotUnrelatedNodes() {
        String g = submit("k1", Gate.PR_OPENED,
                GraphNode.of("a", "x"),
                GraphNode.of("b", "y", "a"),
                GraphNode.of("c", "z", "b"),
                GraphNode.of("other", "independent")).graphId();

        service.onTaskTerminal(platform.finish(platform.taskIdFor("a"), TaskStatus.TIMED_OUT, null));

        var s = statuses(g);
        assertEquals(NodeStatus.FAILED, s.get("a"));
        assertEquals(NodeStatus.SKIPPED, s.get("b"));
        assertEquals(NodeStatus.SKIPPED, s.get("c"));
        assertEquals(NodeStatus.RELEASED, s.get("other"));
    }

    @Test
    void fixingAFailedNodeUnskipsItsDependentsAndStartsTheReadyOnes() {
        String g = submit("k1", Gate.PR_OPENED,
                GraphNode.of("a", "x"),
                GraphNode.of("b", "y", "a"),
                GraphNode.of("c", "z", "b")).graphId();
        service.onTaskTerminal(platform.finish(platform.taskIdFor("a"), TaskStatus.FAILED, null));

        assertTrue(service.recover(g, "a", "agent/a-fixed"));

        var s = statuses(g);
        assertEquals(NodeStatus.SUCCEEDED, s.get("a"));
        assertEquals(NodeStatus.RELEASED, s.get("b"));
        assertEquals(NodeStatus.BLOCKED, s.get("c"));
        assertEquals("agent/a-fixed", platform.requestFor("b").baseBranch());
        assertFalse(service.recover(g, "a", "agent/a-fixed"), "a second recover is a no-op");
    }

    @Test
    void prClosedAfterDependentStartedFlagsItAndSkipsWhatHasNotStarted() {
        String g = submit("k1", Gate.PR_OPENED,
                GraphNode.of("a", "x"),
                GraphNode.of("slow", "another parent"),
                GraphNode.of("b", "started already", "a"),
                GraphNode.of("c", "needs a and slow", "a", "slow")).graphId();
        String taskA = platform.taskIdFor("a");
        service.onTaskTerminal(platform.succeed(taskA));

        service.onPrClosed(taskA);

        assertEquals(NodeStatus.RELEASED, statuses(g).get("b"), "work in flight is not cancelled");
        assertNotNull(row(g, "b").warning());
        assertEquals(NodeStatus.SKIPPED, statuses(g).get("c"));
    }

    @Test
    void rejectionByThePlatformFailsTheNodeWithTheReason() {
        String g = submitChain("k1").graphId();
        platform.rejectEverything("monthly budget exhausted");

        service.onTaskTerminal(platform.succeed(platform.taskIdFor("a")));

        assertEquals(NodeStatus.FAILED, statuses(g).get("b"));
        assertEquals("monthly budget exhausted", row(g, "b").reason());
    }

    @Test
    void predecessorWithoutABranchFailsTheDependentInsteadOfFallingBackToMain() {
        String g = submitChain("k1").graphId();
        String taskA = platform.taskIdFor("a");

        service.onTaskTerminal(new TaskPlatform.TaskOutcome(taskA, TaskStatus.COMPLETED, true, null));

        assertEquals(1, platform.tasksCreated());
        assertEquals(NodeStatus.FAILED, statuses(g).get("b"));
        assertTrue(row(g, "b").reason().contains("no branch"));
    }

    // ------------------------------------------------------------------ validation and replay

    @Test
    void graphWithACycleStoresNothingAndStartsNothing() {
        SubmitResult result = submit("k1", Gate.PR_OPENED,
                GraphNode.of("a", "x", "b"),
                GraphNode.of("b", "y", "a"));

        assertFalse(result.accepted());
        assertNull(result.graphId());
        assertEquals(0, platform.tasksCreated());
        assertTrue(store.graphsWithOpenWork().isEmpty());
    }

    @Test
    void sameRequestTwiceGivesOneGraphAndOneTaskPerNode() {
        SubmitResult first = submitChain("same-key");
        SubmitResult second = submitChain("same-key");

        assertTrue(first.created());
        assertFalse(second.created());
        assertEquals(first.graphId(), second.graphId());
        assertEquals(1, platform.tasksCreated());
    }

    @Test
    void statusIsHiddenFromOtherUsers() {
        String g = submitChain("k1").graphId();

        assertTrue(service.status(g, OWNER).isPresent());
        assertTrue(service.status(g, "someone-else").isEmpty());
        assertEquals("api", service.status(g, OWNER).get().meta().channel());
    }

    // ------------------------------------------------------------------ exactly once

    @Test
    void duplicateCompletionEventStartsBOnce() {
        submitChain("k1");
        var outcome = platform.succeed(platform.taskIdFor("a"));

        service.onTaskTerminal(outcome);
        service.onTaskTerminal(outcome);
        service.sweep();

        assertEquals(2, platform.tasksCreated());
    }

    @Test
    void manyWorkersReleasingTheSameNodeCreateExactlyOneTask() throws Exception {
        String g = submitChain("k1").graphId();
        // The idempotency key alone must not be what saves us: make it as weak as it is in ABCA,
        // where the lookup is an eventually consistent index read. Only the claim is left.
        platform.useStaleIdempotencyRead();
        // Put A into SUCCEEDED by hand so that B is releasable but nothing has released it yet.
        store.transition(g, "a", java.util.EnumSet.of(NodeStatus.RELEASED),
                r -> r.withBranch("agent/a").withStatus(NodeStatus.SUCCEEDED));

        int workers = 32;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(workers);
        for (int i = 0; i < workers; i++) {
            boolean viaSweep = i % 2 == 0; // the event path and the sweep race each other in production
            pool.submit(() -> {
                try {
                    start.await();
                    if (viaSweep) {
                        service.sweep();
                    } else {
                        service.reconcile(g);
                    }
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

        assertEquals(2, platform.tasksCreated(), "A plus exactly one B");
        assertEquals(NodeStatus.RELEASED, statuses(g).get("b"));
    }

    @Test
    void crashBetweenClaimAndCreateIsFinishedByTheSweepWithoutASecondTask() {
        String g = submitChain("k1").graphId();
        platform.crashOnceBeforeCreate();

        assertThrows(IllegalStateException.class,
                () -> service.onTaskTerminal(platform.succeed(platform.taskIdFor("a"))));
        assertEquals(NodeStatus.RELEASING, statuses(g).get("b"), "the claim is held");
        assertEquals(1, platform.tasksCreated());

        service.sweep();
        assertEquals(NodeStatus.RELEASING, statuses(g).get("b"), "a fresh claim is left alone");

        clock.advance(LEASE.plusSeconds(1));
        service.sweep();
        service.sweep();

        assertEquals(2, platform.tasksCreated());
        assertEquals(NodeStatus.RELEASED, statuses(g).get("b"));
    }

    @Test
    void crashAfterCreateButBeforeTheRowWasUpdatedDoesNotCreateASecondTask() {
        String g = submitChain("k1").graphId();
        platform.crashOnceAfterCreate();

        assertThrows(IllegalStateException.class,
                () -> service.onTaskTerminal(platform.succeed(platform.taskIdFor("a"))));
        assertEquals(2, platform.tasksCreated(), "the task exists, the row does not know yet");
        assertEquals(NodeStatus.RELEASING, statuses(g).get("b"));

        clock.advance(LEASE.plusSeconds(1));
        service.sweep();

        assertEquals(2, platform.tasksCreated(), "the retry reused the idempotency key");
        assertEquals(NodeStatus.RELEASED, statuses(g).get("b"));
        assertEquals(platform.taskIdFor("b"), row(g, "b").taskId());
    }

    @Test
    void lostCompletionEventIsPickedUpByTheSweep() {
        String g = submitChain("k1").graphId();
        platform.succeed(platform.taskIdFor("a")); // the task ended, but no event was delivered

        service.sweep();

        assertEquals(NodeStatus.SUCCEEDED, statuses(g).get("a"));
        assertEquals(2, platform.tasksCreated());
    }

    @Test
    void sweepReadsOnlyGraphsWithOpenWork() {
        for (int i = 0; i < 200; i++) {
            submit("done-" + i, Gate.PR_OPENED, GraphNode.of("only", "x"));
            service.onTaskTerminal(platform.succeed("task-" + (i + 1))); // the fake numbers tasks from 1
        }
        String open = submitChain("still-open").graphId();
        assertEquals(java.util.Set.of(open), store.graphsWithOpenWork());

        long before = store.rowsRead();
        service.sweep();
        long read = store.rowsRead() - before;

        assertTrue(read <= 10, "one sweep read " + read + " rows; it must not grow with finished graphs");
    }
}
