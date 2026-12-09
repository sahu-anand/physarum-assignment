package takehome.e1;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decides what should happen next in one graph. Pure: rows in, plan out, no I/O.
 *
 * <p>It looks at the current state of the rows and not at "which event just arrived". That makes
 * it safe to run any number of times, from the event handler and from the sweep alike: the second
 * run on an unchanged graph returns an empty plan. ABCA's {@code computeReconcilePlan} in
 * {@code cdk/src/handlers/shared/orchestration-reconcile.ts} has the same job.
 */
public final class ReconcilePlanner {

    /** {@code skip} maps a node to the failed or skipped predecessor that caused it. */
    public record Plan(List<String> release, Map<String, String> skip) {
        public boolean empty() {
            return release.isEmpty() && skip.isEmpty();
        }
    }

    private ReconcilePlanner() { }

    public static Plan plan(List<NodeRow> rows) {
        Map<String, NodeRow> byId = index(rows);

        // 1. Failure spreads to every waiting node downstream, however many hops away.
        Set<String> dead = new HashSet<>();
        for (NodeRow r : rows) {
            if (r.status() == NodeStatus.FAILED || r.status() == NodeStatus.SKIPPED) {
                dead.add(r.nodeId());
            }
        }
        Map<String, String> skip = new HashMap<>();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (NodeRow r : rows) {
                if (!r.status().waiting() || skip.containsKey(r.nodeId())) {
                    continue;
                }
                for (String dep : r.dependsOn()) {
                    if (dead.contains(dep)) {
                        skip.put(r.nodeId(), dep);
                        dead.add(r.nodeId());
                        changed = true;
                        break;
                    }
                }
            }
        }

        // 2. A waiting node is released only when every predecessor has succeeded.
        List<String> release = new ArrayList<>();
        for (NodeRow r : rows) {
            if (!r.status().waiting() || skip.containsKey(r.nodeId())) {
                continue;
            }
            boolean allDone = r.dependsOn().stream()
                    .allMatch(dep -> byId.get(dep).status() == NodeStatus.SUCCEEDED);
            if (allDone) {
                release.add(r.nodeId());
            }
        }
        return new Plan(List.copyOf(release), Map.copyOf(skip));
    }

    /** Nodes that were skipped because of {@code fixedNodeId}, directly or through other skipped nodes. */
    public static List<String> skippedBecauseOf(List<NodeRow> rows, String fixedNodeId) {
        Set<String> reached = new HashSet<>(Set.of(fixedNodeId));
        List<String> out = new ArrayList<>();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (NodeRow r : rows) {
                if (r.status() == NodeStatus.SKIPPED && !reached.contains(r.nodeId())
                        && r.dependsOn().stream().anyMatch(reached::contains)) {
                    reached.add(r.nodeId());
                    out.add(r.nodeId());
                    changed = true;
                }
            }
        }
        return out;
    }

    /** Nodes that directly or indirectly depend on {@code nodeId}. */
    public static List<String> dependentsOf(List<NodeRow> rows, String nodeId) {
        Set<String> reached = new HashSet<>(Set.of(nodeId));
        List<String> out = new ArrayList<>();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (NodeRow r : rows) {
                if (!reached.contains(r.nodeId()) && r.dependsOn().stream().anyMatch(reached::contains)) {
                    reached.add(r.nodeId());
                    out.add(r.nodeId());
                    changed = true;
                }
            }
        }
        return out;
    }

    static Map<String, NodeRow> index(List<NodeRow> rows) {
        Map<String, NodeRow> byId = new HashMap<>();
        for (NodeRow r : rows) {
            byId.put(r.nodeId(), r);
        }
        return byId;
    }
}
