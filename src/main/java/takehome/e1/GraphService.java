package takehome.e1;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import takehome.e1.BaseBranchSelector.BaseBranch;
import takehome.e1.BaseBranchSelector.MissingBranchException;
import takehome.e1.GraphMeta.Gate;
import takehome.e1.TaskPlatform.CreateTaskRequest;
import takehome.e1.TaskPlatform.CreatedTask;
import takehome.e1.TaskPlatform.TaskOutcome;
import takehome.e1.TaskPlatform.TaskRejectedException;

/**
 * Task dependencies: "task B must start from task A's branch".
 *
 * <p>Entry points, and what each would be in ABCA:
 * <ul>
 *   <li>{@link #submit}: handler for a new {@code POST /v1/task-graphs}</li>
 *   <li>{@link #status}: handler for {@code GET /v1/task-graphs/{id}}</li>
 *   <li>{@link #onTaskTerminal}: the task-table stream consumer (event driven, no scanning)</li>
 *   <li>{@link #onPrMerged} / {@link #onPrClosed}: a GitHub webhook, or the PR-outcome sweep</li>
 *   <li>{@link #sweep}: the scheduled backstop for lost events and half-finished releases</li>
 *   <li>{@link #recover}: un-skip after a failed node was fixed</li>
 * </ul>
 *
 * <p>Every method can be called twice, or by two workers at once, without starting a task twice.
 */
public final class GraphService {

    private static final Set<NodeStatus> WAITING = EnumSet.of(NodeStatus.READY, NodeStatus.BLOCKED);
    private static final Set<NodeStatus> RELEASING = EnumSet.of(NodeStatus.RELEASING);
    private static final Set<NodeStatus> RELEASED = EnumSet.of(NodeStatus.RELEASED);

    public record SubmitRequest(String ownerId, String repo, String defaultBranch, String idempotencyKey,
                                Gate gate, List<GraphNode> nodes) { }

    /** {@code graphId} is null when validation failed. {@code created} is false on a replay. */
    public record SubmitResult(String graphId, boolean created, List<DagValidator.Error> errors) {
        public boolean accepted() {
            return errors.isEmpty();
        }
    }

    public record GraphStatus(GraphMeta meta, List<NodeRow> nodes) { }

    private final OrchestrationStore store;
    private final TaskPlatform tasks;
    private final Clock clock;
    private final Duration claimLease;

    /**
     * @param claimLease how long a releaser may hold a claim before the sweep is allowed to take it
     *                   over. It must be longer than the slowest task creation.
     */
    public GraphService(OrchestrationStore store, TaskPlatform tasks, Clock clock, Duration claimLease) {
        this.store = store;
        this.tasks = tasks;
        this.clock = clock;
        this.claimLease = claimLease;
    }

    // ------------------------------------------------------------------ submit / status

    public SubmitResult submit(SubmitRequest req) {
        // Validate first. A bad graph stores nothing and starts nothing.
        DagValidator.Result checked = DagValidator.validate(req.nodes());
        if (!checked.valid()) {
            return new SubmitResult(null, false, checked.errors());
        }
        // The graph id comes from the caller's idempotency key, so a retried request finds the same graph.
        String graphId = "g-" + sha256(req.ownerId() + "|" + req.idempotencyKey()).substring(0, 16);
        Gate gate = req.gate() == null ? Gate.PR_OPENED : req.gate();
        GraphMeta meta = new GraphMeta(graphId, req.ownerId(), req.repo(), req.defaultBranch(), gate, "api");
        List<NodeRow> rows = req.nodes().stream().map(n -> NodeRow.seed(graphId, n)).toList();

        boolean created = store.createGraph(meta, rows);
        // Reconcile on a replay too: if the first call died after the write, this finishes its work.
        reconcile(graphId);
        return new SubmitResult(graphId, created, List.of());
    }

    /** Empty when the graph does not exist or belongs to someone else. The caller should answer 404 for both. */
    public Optional<GraphStatus> status(String graphId, String callerId) {
        return store.meta(graphId)
                .filter(meta -> meta.ownerId().equals(callerId))
                .map(meta -> new GraphStatus(meta, store.rows(graphId)));
    }

    // ------------------------------------------------------------------ events

    /** A task reached a terminal status. Safe to deliver more than once. */
    public void onTaskTerminal(TaskOutcome outcome) {
        Optional<NodeRow> found = store.findByTaskId(outcome.taskId());
        if (found.isEmpty()) {
            return; // an ordinary task, not part of a graph
        }
        NodeRow row = found.get();
        GraphMeta meta = store.meta(row.graphId()).orElseThrow();

        if (!outcome.success()) {
            String why = outcome.status() == TaskPlatform.TaskStatus.COMPLETED
                    ? "task completed but its build failed"
                    : "task ended as " + outcome.status();
            store.transition(row.graphId(), row.nodeId(), RELEASED, r -> r.withStatus(NodeStatus.FAILED, why));
        } else if (meta.gate() == Gate.PR_OPENED) {
            store.transition(row.graphId(), row.nodeId(), RELEASED,
                    r -> r.withBranch(outcome.branch()).withStatus(NodeStatus.SUCCEEDED));
        } else {
            // MERGED gate: the PR is open but not accepted yet. Remember the branch and keep waiting.
            store.transition(row.graphId(), row.nodeId(), RELEASED, r -> r.withBranch(outcome.branch()));
        }
        reconcile(row.graphId());
    }

    public void onPrMerged(String taskId) {
        store.findByTaskId(taskId).ifPresent(row -> {
            store.transition(row.graphId(), row.nodeId(), RELEASED, r -> r.withStatus(NodeStatus.SUCCEEDED));
            reconcile(row.graphId());
        });
    }

    /**
     * The PR was closed without merging. Dependents that have not started are skipped.
     * Dependents that already started are flagged, not cancelled: a person decides what to do with them.
     */
    public void onPrClosed(String taskId) {
        store.findByTaskId(taskId).ifPresent(row -> {
            String why = "PR closed without merging";
            Optional<NodeRow> failed = store.transition(row.graphId(), row.nodeId(),
                    EnumSet.of(NodeStatus.RELEASED, NodeStatus.SUCCEEDED), r -> r.withStatus(NodeStatus.FAILED, why));
            if (failed.isEmpty()) {
                return;
            }
            List<NodeRow> rows = store.rows(row.graphId());
            for (String dependent : ReconcilePlanner.dependentsOf(rows, row.nodeId())) {
                store.transition(row.graphId(), dependent,
                        EnumSet.of(NodeStatus.RELEASING, NodeStatus.RELEASED, NodeStatus.SUCCEEDED),
                        r -> r.withWarning("predecessor " + row.nodeId() + ": " + why));
            }
            reconcile(row.graphId());
        });
    }

    /**
     * A failed node was fixed (for example by a follow-up task on its PR). The node becomes
     * SUCCEEDED and everything that was skipped because of it goes back to waiting.
     */
    public boolean recover(String graphId, String nodeId, String fixedBranch) {
        Optional<NodeRow> fixed = store.transition(graphId, nodeId, EnumSet.of(NodeStatus.FAILED),
                r -> r.withBranch(fixedBranch).withStatus(NodeStatus.SUCCEEDED, null));
        if (fixed.isEmpty()) {
            return false;
        }
        for (String skipped : ReconcilePlanner.skippedBecauseOf(store.rows(graphId), nodeId)) {
            store.transition(graphId, skipped, EnumSet.of(NodeStatus.SKIPPED),
                    r -> r.withStatus(NodeStatus.BLOCKED, null));
        }
        reconcile(graphId);
        return true;
    }

    // ------------------------------------------------------------------ backstop

    /**
     * Scheduled backstop. Reads only graphs that still have open nodes, never finished history.
     * Repairs two things: a release that stopped half way, and a completion event that never arrived.
     */
    public void sweep() {
        for (String graphId : store.graphsWithOpenWork()) {
            for (NodeRow row : store.rows(graphId)) {
                if (row.status() == NodeStatus.RELEASING) {
                    takeOverExpiredClaim(row);
                } else if (row.status() == NodeStatus.RELEASED && row.branch() == null) {
                    tasks.terminalOutcome(row.taskId()).ifPresent(this::onTaskTerminal);
                }
            }
            reconcile(graphId);
        }
    }

    // ------------------------------------------------------------------ internals

    /** Bring one graph forward as far as its current rows allow. */
    void reconcile(String graphId) {
        List<NodeRow> rows = store.rows(graphId);
        ReconcilePlanner.Plan plan = ReconcilePlanner.plan(rows);
        plan.skip().forEach((nodeId, cause) -> store.transition(graphId, nodeId, WAITING,
                r -> r.withStatus(NodeStatus.SKIPPED, "predecessor " + cause + " did not succeed")));
        for (String nodeId : plan.release()) {
            release(graphId, nodeId);
        }
    }

    /**
     * Start one node's task, at most once.
     *
     * <p>Step 1 is the claim: a conditional write from a waiting status to RELEASING. Of any number
     * of concurrent callers exactly one gets through. Step 2 creates the task with an idempotency
     * key built from the graph and node id, which covers a retry of step 2 after a crash
     * (see {@link #takeOverExpiredClaim}).
     * The claim has to come first: an idempotency lookup on its own is a read followed by a write,
     * and two callers can both pass the read.
     */
    void release(String graphId, String nodeId) {
        Instant now = clock.instant();
        Optional<NodeRow> claimed = store.transition(graphId, nodeId, WAITING,
                r -> r.withStatus(NodeStatus.RELEASING).withClaim(now));
        claimed.ifPresent(this::finishRelease);
    }

    /**
     * A row still in RELEASING is either being released right now or was abandoned by a crash.
     * The sweep cannot tell which, so it waits for the claim's lease to run out and then takes the
     * claim over with another conditional write. Without the lease, the sweep would race the worker
     * that is still creating the task.
     */
    private void takeOverExpiredClaim(NodeRow seen) {
        Instant now = clock.instant();
        if (seen.claimedAt() != null && seen.claimedAt().plus(claimLease).isAfter(now)) {
            return; // someone may still be working on it
        }
        store.transitionIf(seen.graphId(), seen.nodeId(),
                r -> r.status() == NodeStatus.RELEASING && java.util.Objects.equals(r.claimedAt(), seen.claimedAt()),
                r -> r.withClaim(now))
                .ifPresent(this::finishRelease); // same idempotency key as the first attempt
    }

    private void finishRelease(NodeRow row) {
        String graphId = row.graphId();
        GraphMeta meta = store.meta(graphId).orElseThrow();
        Map<String, NodeRow> byId = ReconcilePlanner.index(store.rows(graphId));
        try {
            BaseBranch base = BaseBranchSelector.select(row, byId, meta);
            CreatedTask task = tasks.create(new CreateTaskRequest(
                    graphId + "_" + row.nodeId(), meta.ownerId(), meta.repo(), row.description(),
                    base.baseBranch(), base.mergeBranches(), graphId, row.nodeId()));
            store.transition(graphId, row.nodeId(), RELEASING,
                    r -> r.withTask(task.taskId()).withStatus(NodeStatus.RELEASED));
        } catch (TaskRejectedException | MissingBranchException e) {
            // A definite "no". Record why, so the node does not sit in RELEASING forever.
            store.transition(graphId, row.nodeId(), RELEASING, r -> r.withStatus(NodeStatus.FAILED, e.getMessage()));
            reconcile(graphId);
        }
        // Any other exception (a crash, a timeout) leaves the row in RELEASING for the sweep to finish.
    }

    private static String sha256(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
