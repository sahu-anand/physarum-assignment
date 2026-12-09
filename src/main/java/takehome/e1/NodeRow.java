package takehome.e1;

import java.time.Instant;
import java.util.List;

/**
 * One row per node, keyed by (graphId, nodeId). Immutable: every change goes through
 * {@link OrchestrationStore#transitionIf} so it can be made conditional on the current row.
 *
 * @param claimedAt when a releaser claimed the node; the claim is a lease that the sweep may
 *                  take over only after it has expired
 * @param branch    the branch the node's task pushed; set when the task finishes
 * @param reason    why the node failed or was skipped
 * @param warning   set on a node that already started when a predecessor's PR was later closed
 */
public record NodeRow(String graphId, String nodeId, String description, List<String> dependsOn,
                      NodeStatus status, Instant claimedAt, String taskId, String branch,
                      String reason, String warning) {

    public static NodeRow seed(String graphId, GraphNode node) {
        NodeStatus first = node.dependsOn().isEmpty() ? NodeStatus.READY : NodeStatus.BLOCKED;
        return new NodeRow(graphId, node.id(), node.description(), node.dependsOn(), first,
                null, null, null, null, null);
    }

    public NodeRow withStatus(NodeStatus next) {
        return new NodeRow(graphId, nodeId, description, dependsOn, next, claimedAt, taskId, branch, reason, warning);
    }

    public NodeRow withStatus(NodeStatus next, String why) {
        return new NodeRow(graphId, nodeId, description, dependsOn, next, claimedAt, taskId, branch, why, warning);
    }

    public NodeRow withClaim(Instant at) {
        return new NodeRow(graphId, nodeId, description, dependsOn, status, at, taskId, branch, reason, warning);
    }

    public NodeRow withTask(String newTaskId) {
        return new NodeRow(graphId, nodeId, description, dependsOn, status, claimedAt, newTaskId, branch, reason, warning);
    }

    public NodeRow withBranch(String newBranch) {
        return new NodeRow(graphId, nodeId, description, dependsOn, status, claimedAt, taskId, newBranch, reason, warning);
    }

    public NodeRow withWarning(String newWarning) {
        return new NodeRow(graphId, nodeId, description, dependsOn, status, claimedAt, taskId, branch, reason, newWarning);
    }
}
