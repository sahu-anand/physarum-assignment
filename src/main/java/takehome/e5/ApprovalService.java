package takehome.e5;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import takehome.e5.PendingAction.Status;
import takehome.e5.RiskPolicy.Decision;

/**
 * "Ask a person before a risky action", for a chat agent.
 *
 * <p>ABCA already does this for its coding agent: a hook blocks the tool call, writes an approval
 * row with a hash of the tool input, and the same process resumes when the row is approved
 * ({@code agent/src/hooks.py}, {@code cdk/src/handlers/approve-task.ts}). A chat agent cannot hold
 * a call open like that, because the turn ends. So here the wait lives in storage:
 *
 * <ol>
 *   <li>{@link #propose}: the policy decides. A risky call is stored with its exact arguments and
 *       their hash, and the turn ends with "waiting for approval".</li>
 *   <li>{@link #approve}: a second person approves the hash they were shown. The service then runs
 *       the stored arguments itself. The model is not asked again, so it cannot change the amount
 *       between approval and execution.</li>
 *   <li>{@link #outcomeForAgent}: the next turn tells the user what happened.</li>
 * </ol>
 */
public final class ApprovalService {

    public static final String APPROVER_ROLE = "refund_approver";

    public record ToolCall(String tool, Map<String, Object> args) { }

    public record Person(String id, Set<String> roles) { }

    /** Runs a tool. Must be idempotent on {@code idempotencyKey}: a retry must not pay twice. */
    public interface ToolExecutor {
        String execute(String tool, Map<String, Object> args, String idempotencyKey);
    }

    public enum ProposalKind { EXECUTED, PENDING_APPROVAL, DENIED }

    /** {@code actionId}, {@code preview} and {@code argsSha256} are set only for PENDING_APPROVAL. */
    public record Proposal(ProposalKind kind, String actionId, String preview, String argsSha256,
                           String result, String reason) { }

    public enum DecisionResult {
        EXECUTED, DENIED, NOT_FOUND, FORBIDDEN_ROLE, FORBIDDEN_SELF_APPROVAL, HASH_MISMATCH,
        EXPIRED, ALREADY_DECIDED, REFUSED_ARGS_CHANGED, EXECUTION_FAILED
    }

    public record AuditEntry(Instant at, String actionId, String actor, String event, String detail) { }

    private final RiskPolicy policy;
    private final PendingActionStore store;
    private final ToolExecutor executor;
    private final Clock clock;
    private final Duration timeToDecide;
    private final List<AuditEntry> audit = Collections.synchronizedList(new ArrayList<>());

    public ApprovalService(RiskPolicy policy, PendingActionStore store, ToolExecutor executor,
                           Clock clock, Duration timeToDecide) {
        this.policy = policy;
        this.store = store;
        this.executor = executor;
        this.clock = clock;
        this.timeToDecide = timeToDecide;
    }

    // ------------------------------------------------------------------ the agent's side

    /** Called from the agent's tool layer, before any tool runs. */
    public Proposal propose(String requesterId, String sessionId, ToolCall call) {
        Map<String, Object> args = deepCopy(call.args());
        Decision decision = policy.decide(call.tool(), args);
        switch (decision.outcome()) {
            case DENY -> {
                record(null, requesterId, "denied_by_policy", call.tool() + ": " + decision.reason());
                return new Proposal(ProposalKind.DENIED, null, null, null, null, decision.reason());
            }
            case ALLOW -> {
                String key = "direct-" + UUID.randomUUID();
                String result = executor.execute(call.tool(), args, key);
                record(null, requesterId, "executed_without_approval", call.tool());
                return new Proposal(ProposalKind.EXECUTED, null, null, null, result, decision.reason());
            }
            default -> {
                Instant now = clock.instant();
                PendingAction action = new PendingAction(UUID.randomUUID().toString(), requesterId, sessionId,
                        call.tool(), args, CanonicalJson.sha256(args), Status.PENDING,
                        now, now.plus(timeToDecide), null, null, null, null);
                store.create(action);
                record(action.id(), requesterId, "approval_requested", action.preview());
                return new Proposal(ProposalKind.PENDING_APPROVAL, action.id(), action.preview(),
                        action.argsSha256(), null, decision.reason());
            }
        }
    }

    /** What the agent may tell the user on a later turn. Only the requester's own actions are visible. */
    public Optional<PendingAction> outcomeForAgent(String actionId, String requesterId) {
        return store.get(actionId).filter(a -> a.requesterId().equals(requesterId));
    }

    // ------------------------------------------------------------------ the approver's side

    /**
     * @param seenSha256 the hash shown on the approver's screen. It must equal the stored hash, so an
     *                   approval can never land on arguments the approver did not see.
     */
    public DecisionResult approve(String actionId, Person approver, String seenSha256) {
        Optional<PendingAction> found = store.get(actionId);
        if (found.isEmpty()) {
            return DecisionResult.NOT_FOUND;
        }
        PendingAction action = found.get();
        DecisionResult blocked = checkApprover(action, approver);
        if (blocked != null) {
            return blocked;
        }
        if (!action.argsSha256().equals(seenSha256)) {
            record(actionId, approver.id(), "approve_rejected", "hash on screen does not match the stored hash");
            return DecisionResult.HASH_MISMATCH;
        }
        Instant now = clock.instant();
        if (now.isAfter(action.expiresAt())) {
            expire(action, now);
            return DecisionResult.EXPIRED;
        }
        // Single use: only one caller can move PENDING to APPROVED.
        Optional<PendingAction> approved = store.transition(actionId, EnumSet.of(Status.PENDING),
                a -> a.decided(Status.APPROVED, approver.id(), now, null));
        if (approved.isEmpty()) {
            return DecisionResult.ALREADY_DECIDED;
        }
        record(actionId, approver.id(), "approved", action.argsSha256());
        return execute(approved.get());
    }

    public DecisionResult deny(String actionId, Person approver, String reason) {
        Optional<PendingAction> found = store.get(actionId);
        if (found.isEmpty()) {
            return DecisionResult.NOT_FOUND;
        }
        if (!approver.roles().contains(APPROVER_ROLE)) {
            record(actionId, approver.id(), "deny_rejected", "missing role");
            return DecisionResult.FORBIDDEN_ROLE;
        }
        Optional<PendingAction> denied = store.transition(actionId, EnumSet.of(Status.PENDING),
                a -> a.decided(Status.DENIED, approver.id(), clock.instant(), reason));
        if (denied.isEmpty()) {
            return DecisionResult.ALREADY_DECIDED;
        }
        record(actionId, approver.id(), "denied", reason);
        return DecisionResult.DENIED;
    }

    // ------------------------------------------------------------------ scheduled jobs

    /** Pending actions past their deadline become EXPIRED. No answer means no. */
    public int expireDue() {
        Instant now = clock.instant();
        int count = 0;
        for (PendingAction a : store.withStatus(Status.PENDING)) {
            if (now.isAfter(a.expiresAt()) && expire(a, now)) {
                count++;
            }
        }
        return count;
    }

    /** Finishes actions that were approved but whose execution did not complete (crash, timeout). */
    public int retryApproved() {
        int count = 0;
        for (PendingAction a : store.withStatus(Status.APPROVED)) {
            if (execute(a) == DecisionResult.EXECUTED) {
                count++;
            }
        }
        return count;
    }

    public List<AuditEntry> audit() {
        synchronized (audit) {
            return List.copyOf(audit);
        }
    }

    // ------------------------------------------------------------------ internals

    private DecisionResult checkApprover(PendingAction action, Person approver) {
        if (!approver.roles().contains(APPROVER_ROLE)) {
            record(action.id(), approver.id(), "approve_rejected", "missing role");
            return DecisionResult.FORBIDDEN_ROLE;
        }
        // Four eyes: whoever asked for the refund cannot be the one who approves it.
        if (approver.id().equals(action.requesterId())) {
            record(action.id(), approver.id(), "approve_rejected", "requester tried to approve own action");
            return DecisionResult.FORBIDDEN_SELF_APPROVAL;
        }
        return null;
    }

    private DecisionResult execute(PendingAction approved) {
        // Re-check the stored arguments against the approved hash right before running them.
        // ABCA does not need this step: its hook is still blocked on the same in-memory call.
        // Here the arguments sat in storage while a person decided, so they are verified again.
        if (!CanonicalJson.sha256(approved.args()).equals(approved.argsSha256())) {
            store.transition(approved.id(), EnumSet.of(Status.APPROVED),
                    a -> a.finished(Status.REFUSED, "stored arguments do not match the approved hash"));
            record(approved.id(), "system", "refused", "arguments changed after approval");
            return DecisionResult.REFUSED_ARGS_CHANGED;
        }
        String result;
        try {
            // The action id is the idempotency key, so a retry after a timeout cannot pay twice.
            result = executor.execute(approved.tool(), approved.args(), approved.id());
        } catch (RuntimeException e) {
            record(approved.id(), "system", "execution_failed", e.getMessage());
            return DecisionResult.EXECUTION_FAILED; // stays APPROVED; retryApproved() will try again
        }
        store.transition(approved.id(), EnumSet.of(Status.APPROVED), a -> a.finished(Status.EXECUTED, result));
        record(approved.id(), "system", "executed", result);
        return DecisionResult.EXECUTED;
    }

    private boolean expire(PendingAction action, Instant now) {
        boolean expired = store.transition(action.id(), EnumSet.of(Status.PENDING),
                a -> a.decided(Status.EXPIRED, "system", now, "nobody decided before the deadline")).isPresent();
        if (expired) {
            record(action.id(), "system", "expired", null);
        }
        return expired;
    }

    private void record(String actionId, String actor, String event, String detail) {
        audit.add(new AuditEntry(clock.instant(), actionId, actor, event, detail));
    }

    /** The stored arguments must not share any mutable object with the caller's map. */
    private static Map<String, Object> deepCopy(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> copy.put(k, copyValue(v)));
        return Collections.unmodifiableMap(copy);
    }

    @SuppressWarnings("unchecked")
    private static Object copyValue(Object v) {
        if (v instanceof Map<?, ?> m) {
            return deepCopy((Map<String, Object>) m);
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            l.forEach(item -> out.add(copyValue(item)));
            return Collections.unmodifiableList(out);
        }
        return v;
    }
}
