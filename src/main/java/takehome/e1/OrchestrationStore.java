package takehome.e1;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Storage for graphs. The shape follows ABCA's OrchestrationTable
 * ({@code cdk/src/handlers/shared/orchestration-store.ts}): partition key = graph id,
 * sort key = node id, plus an index from task id back to the node.
 *
 * <p>The two write methods are conditional, like a DynamoDB {@code ConditionExpression}.
 * Everything that must happen only once is built on them.
 */
public interface OrchestrationStore {

    /** Create-only write of the whole graph. Returns false, and writes nothing, if the graph id exists. */
    boolean createGraph(GraphMeta meta, List<NodeRow> rows);

    Optional<GraphMeta> meta(String graphId);

    /** One query: every row of one graph. */
    List<NodeRow> rows(String graphId);

    /**
     * Conditional update: apply {@code change} only if {@code condition} holds for the current row.
     * Returns the new row, or empty if the condition failed. Atomic per row.
     */
    Optional<NodeRow> transitionIf(String graphId, String nodeId, Predicate<NodeRow> condition, UnaryOperator<NodeRow> change);

    /** The common case: the condition is "current status is one of {@code from}". */
    default Optional<NodeRow> transition(String graphId, String nodeId, Set<NodeStatus> from, UnaryOperator<NodeRow> change) {
        return transitionIf(graphId, nodeId, row -> from.contains(row.status()), change);
    }

    /** Index lookup: which node does this task belong to? Empty for a task outside any graph. */
    Optional<NodeRow> findByTaskId(String taskId);

    /** Sparse index: only graphs that still have a node in an open status. Used by the sweep. */
    Set<String> graphsWithOpenWork();

    /** Number of node rows read so far. Lets a test prove a pass did not scan history. */
    long rowsRead();
}
