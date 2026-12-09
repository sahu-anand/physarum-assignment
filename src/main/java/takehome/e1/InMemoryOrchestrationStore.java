package takehome.e1;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * In-memory stand-in for the DynamoDB table. Each write uses {@code ConcurrentHashMap.compute},
 * which is atomic per key, so a conditional write here behaves like one there: of two callers
 * racing on the same row, exactly one sees its condition hold.
 */
public final class InMemoryOrchestrationStore implements OrchestrationStore {

    private record Key(String graphId, String nodeId) { }

    private final Map<String, GraphMeta> metas = new ConcurrentHashMap<>();
    private final Map<String, List<String>> nodeIds = new ConcurrentHashMap<>();
    private final Map<Key, NodeRow> rows = new ConcurrentHashMap<>();
    private final Map<String, Key> byTaskId = new ConcurrentHashMap<>();
    private final Set<String> open = ConcurrentHashMap.newKeySet();
    private final AtomicLong rowsRead = new AtomicLong();

    @Override
    public boolean createGraph(GraphMeta meta, List<NodeRow> seedRows) {
        if (metas.putIfAbsent(meta.graphId(), meta) != null) {
            return false;
        }
        List<String> ids = new ArrayList<>();
        for (NodeRow r : seedRows) {
            rows.put(new Key(r.graphId(), r.nodeId()), r);
            ids.add(r.nodeId());
        }
        nodeIds.put(meta.graphId(), List.copyOf(ids));
        open.add(meta.graphId());
        return true;
    }

    @Override
    public Optional<GraphMeta> meta(String graphId) {
        return Optional.ofNullable(metas.get(graphId));
    }

    @Override
    public List<NodeRow> rows(String graphId) {
        List<NodeRow> out = new ArrayList<>();
        for (String id : nodeIds.getOrDefault(graphId, List.of())) {
            NodeRow r = rows.get(new Key(graphId, id));
            if (r != null) {
                out.add(r);
            }
        }
        rowsRead.addAndGet(out.size());
        return out;
    }

    @Override
    public Optional<NodeRow> transitionIf(String graphId, String nodeId, Predicate<NodeRow> condition, UnaryOperator<NodeRow> change) {
        NodeRow[] written = new NodeRow[1];
        rows.computeIfPresent(new Key(graphId, nodeId), (key, current) -> {
            if (!condition.test(current)) {
                return current;
            }
            NodeRow next = change.apply(current);
            written[0] = next;
            if (next.taskId() != null) {
                byTaskId.put(next.taskId(), key);
            }
            return next;
        });
        if (written[0] != null) {
            refreshOpenIndex(graphId);
        }
        return Optional.ofNullable(written[0]);
    }

    @Override
    public Optional<NodeRow> findByTaskId(String taskId) {
        Key key = byTaskId.get(taskId);
        if (key == null) {
            return Optional.empty();
        }
        rowsRead.incrementAndGet();
        return Optional.ofNullable(rows.get(key));
    }

    @Override
    public Set<String> graphsWithOpenWork() {
        return Set.copyOf(open);
    }

    @Override
    public long rowsRead() {
        return rowsRead.get();
    }

    /** Index maintenance. Not counted as reads: in DynamoDB the sparse index is kept by the table itself. */
    private void refreshOpenIndex(String graphId) {
        boolean anyOpen = false;
        for (String id : nodeIds.getOrDefault(graphId, List.of())) {
            NodeRow r = rows.get(new Key(graphId, id));
            if (r != null && r.status().open()) {
                anyOpen = true;
                break;
            }
        }
        if (anyOpen) {
            open.add(graphId);
        } else {
            open.remove(graphId);
        }
    }
}
