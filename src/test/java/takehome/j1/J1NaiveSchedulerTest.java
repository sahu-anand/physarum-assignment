package takehome.j1;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import takehome.j1.NaiveScheduler.Status;

/**
 * The three tests from J1, run against the AI tool's answer as written ({@link NaiveScheduler}).
 *
 * <p>Each test here passes by observing the defect, so the build stays green while the evidence
 * stays in the repo. {@link J1ThreeTests} runs the same three scenarios against the E1
 * implementation, where the correct behaviour is asserted.
 */
class J1NaiveSchedulerTest {

    // ------------------------------------------------------------------ Test 1: exactly-once start

    @Test
    void test1_twoOverlappingScansStartTheSameTaskTwice() throws Exception {
        NaiveScheduler scheduler = new NaiveScheduler();
        scheduler.submit("a");
        scheduler.submit("b", "a");
        scheduler.finish("a", Status.COMPLETED, true);
        scheduler.slowDown(50); // a slow run that is still going when the next tick fires

        int overlappingTicks = 4;
        ExecutorService pool = Executors.newFixedThreadPool(overlappingTicks);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(overlappingTicks);
        for (int i = 0; i < overlappingTicks; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    scheduler.tick();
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

        // DEFECT: every overlapping scan read "B is waiting, A is COMPLETED" and each one started B.
        assertTrue(scheduler.agentsStartedFor("b") > 1,
                "expected the defect: B started " + scheduler.agentsStartedFor("b") + " time(s)");
    }

    // ------------------------------------------------------------------ Test 2: gate and base branch

    @Test
    void test2_completedWithAFailedBuildStillStartsTheDependent() {
        NaiveScheduler scheduler = new NaiveScheduler();
        scheduler.submit("a");
        scheduler.submit("b", "a");
        scheduler.finish("a", Status.COMPLETED, false); // PR opened, build broken

        scheduler.tick();

        // DEFECT: COMPLETED was taken to mean "good". B is now building on a broken branch.
        assertEquals(Status.RUNNING, scheduler.task("b").status());
    }

    @Test
    void test2_failedPredecessorLeavesTheDependentWaitingForeverWithNoReason() {
        NaiveScheduler scheduler = new NaiveScheduler();
        scheduler.submit("a");
        scheduler.submit("b", "a");
        scheduler.finish("a", Status.FAILED, null);

        for (int minute = 0; minute < 60; minute++) {
            scheduler.tick();
        }

        // DEFECT: an hour of ticks later B is still WAITING. Nothing marks it skipped or says why.
        assertEquals(Status.WAITING, scheduler.task("b").status());
    }

    @Test
    void test2_dependentStartsFromTheDefaultBranchAndCannotSeeTheWorkItDependsOn() {
        NaiveScheduler scheduler = new NaiveScheduler();
        scheduler.submit("a");
        scheduler.submit("b", "a");
        scheduler.finish("a", Status.COMPLETED, true); // A's PR is open, not merged

        scheduler.tick();

        // DEFECT: A's column exists only on A's branch, and B was started from main.
        assertEquals("main", scheduler.task("b").baseBranch());
    }

    // ------------------------------------------------------------------ Test 3: validation and scale

    @Test
    void test3_aCycleIsAcceptedAndThenNothingEverStarts() {
        NaiveScheduler scheduler = new NaiveScheduler();
        scheduler.submit("a", "b");
        scheduler.submit("b", "a");

        for (int minute = 0; minute < 60; minute++) {
            scheduler.tick();
        }

        // DEFECT: no error at submit, no error later, and both tasks wait on each other forever.
        assertEquals(0, scheduler.agentsStartedFor("a") + scheduler.agentsStartedFor("b"));
        assertEquals(Status.WAITING, scheduler.task("a").status());
    }

    @Test
    void test3_oneScanReadsEveryFinishedTaskToFindTenWaitingOnes() {
        NaiveScheduler scheduler = new NaiveScheduler();
        int finished = 20_000;
        for (int i = 0; i < finished; i++) {
            scheduler.submit("old-" + i);
            scheduler.finish("old-" + i, Status.COMPLETED, true);
        }
        scheduler.submit("blocker");
        for (int i = 0; i < 10; i++) {
            scheduler.submit("waiting-" + i, "blocker");
        }

        long before = scheduler.rowsRead();
        scheduler.tick();
        long read = scheduler.rowsRead() - before;

        // DEFECT: the cost of a pass follows the size of history, not the amount of pending work.
        assertEquals(finished + 11, read);
    }
}
