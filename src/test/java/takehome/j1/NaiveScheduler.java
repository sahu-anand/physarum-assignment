package takehome.j1;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The AI tool's answer to E1, written out as literally as possible:
 *
 * <blockquote>"Add a depends_on list to each task. Run a scheduled function every minute that scans
 * all tasks and starts any whose dependencies are COMPLETED."</blockquote>
 *
 * <p>This class exists only so the three tests can be run against it. Nothing here is a fix.
 * Where the answer is silent (what B starts from, what happens when A fails) the code does the
 * simplest thing, because that is what an implementer given only that sentence would do.
 */
final class NaiveScheduler {

    enum Status { WAITING, RUNNING, COMPLETED, FAILED }

    /** {@code buildPassed} is recorded on the task, as in ABCA, but the answer never looks at it. */
    record Task(String id, List<String> dependsOn, Status status, Boolean buildPassed, String baseBranch) {
        Task with(Status next) {
            return new Task(id, dependsOn, next, buildPassed, baseBranch);
        }
    }

    private final Map<String, Task> table = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> agentsStarted = new ConcurrentHashMap<>();
    private final AtomicLong rowsRead = new AtomicLong();
    private volatile long pauseBetweenReadAndWriteMs;

    /** "Add a depends_on list to each task." No validation was asked for, so there is none. */
    void submit(String id, String... dependsOn) {
        table.put(id, new Task(id, List.of(dependsOn), Status.WAITING, null, null));
    }

    void finish(String id, Status status, Boolean buildPassed) {
        Task t = table.get(id);
        table.put(id, new Task(t.id(), t.dependsOn(), status, buildPassed, t.baseBranch()));
    }

    /** "A scheduled function ... that scans all tasks and starts any whose dependencies are COMPLETED." */
    void tick() {
        List<Task> all = new ArrayList<>(table.values()); // the scan: every row, finished or not
        rowsRead.addAndGet(all.size());
        for (Task task : all) {
            if (task.status() != Status.WAITING) {
                continue;
            }
            boolean ready = task.dependsOn().stream().allMatch(dep -> {
                Task d = table.get(dep);
                return d != null && d.status() == Status.COMPLETED;
            });
            if (ready) {
                pause(); // a real scan and a real "start task" call are not instantaneous either
                start(task);
            }
        }
    }

    private void start(Task task) {
        agentsStarted.computeIfAbsent(task.id(), k -> new AtomicLong()).incrementAndGet();
        // The answer does not say what B starts from, so it starts from the default branch.
        table.put(task.id(), new Task(task.id(), task.dependsOn(), Status.RUNNING, null, "main"));
    }

    // ---- observations and test controls

    long agentsStartedFor(String id) {
        AtomicLong n = agentsStarted.get(id);
        return n == null ? 0 : n.get();
    }

    Task task(String id) {
        return table.get(id);
    }

    long rowsRead() {
        return rowsRead.get();
    }

    void slowDown(long ms) {
        pauseBetweenReadAndWriteMs = ms;
    }

    private void pause() {
        if (pauseBetweenReadAndWriteMs > 0) {
            try {
                Thread.sleep(pauseBetweenReadAndWriteMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
