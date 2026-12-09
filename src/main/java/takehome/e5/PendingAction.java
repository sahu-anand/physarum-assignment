package takehome.e5;

import java.time.Instant;
import java.util.Map;

/**
 * A risky tool call that is waiting for a person. Stored outside the agent process, because a chat
 * turn ends long before anyone approves.
 *
 * @param args       the exact arguments that will run if approved; never taken from the model again
 * @param argsSha256 hash of {@code args} at the moment the action was proposed
 */
public record PendingAction(String id, String requesterId, String sessionId, String tool,
                            Map<String, Object> args, String argsSha256, Status status,
                            Instant createdAt, Instant expiresAt,
                            String decidedBy, Instant decidedAt, String decisionReason, String result) {

    public enum Status {
        PENDING,
        /** Approved, execution not confirmed yet. Safe to retry: the executor is idempotent on the action id. */
        APPROVED,
        EXECUTED,
        DENIED,
        /** Nobody decided in time. Treated as a denial. */
        EXPIRED,
        /** Approved, but the stored arguments no longer match the approved hash. Nothing was executed. */
        REFUSED
    }

    public PendingAction decided(Status next, String by, Instant at, String reason) {
        return new PendingAction(id, requesterId, sessionId, tool, args, argsSha256, next,
                createdAt, expiresAt, by, at, reason, result);
    }

    public PendingAction finished(Status next, String newResult) {
        return new PendingAction(id, requesterId, sessionId, tool, args, argsSha256, next,
                createdAt, expiresAt, decidedBy, decidedAt, decisionReason, newResult);
    }

    /** What the approver is shown: every argument, in the canonical form that was hashed. */
    public String preview() {
        return tool + " " + CanonicalJson.encode(args);
    }
}
