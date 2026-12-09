package takehome.e1;

/**
 * Gating state of one node. This is separate from the task's own status on purpose:
 * the task row is written by the agent, the gating row only by the control plane.
 *
 * <pre>
 * READY/BLOCKED -> RELEASING -> RELEASED -> SUCCEEDED
 *                                        -> FAILED
 * BLOCKED -> SKIPPED            (a predecessor failed)
 * SKIPPED -> BLOCKED            (the failed predecessor was fixed)
 * </pre>
 */
public enum NodeStatus {
    /** No dependencies; can be released at once. */
    READY,
    /** Waiting for predecessors. */
    BLOCKED,
    /** One releaser has claimed the node and is creating its task. */
    RELEASING,
    /** The task exists and is running (or waiting for its PR to merge). */
    RELEASED,
    SUCCEEDED,
    FAILED,
    /** Never started because a predecessor failed. */
    SKIPPED;

    public boolean waiting() {
        return this == READY || this == BLOCKED;
    }

    public boolean open() {
        return this == READY || this == BLOCKED || this == RELEASING || this == RELEASED;
    }
}
