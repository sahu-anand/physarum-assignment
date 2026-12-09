package takehome.e1;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks a submitted graph before anything is stored or started.
 *
 * <p>Pure function, no I/O. It plays the role of ABCA's {@code validateDag} in
 * {@code cdk/src/handlers/shared/orchestration-dag.ts}: reject duplicates, edges that point
 * at a missing node, and cycles, and return the nodes in dependency layers.
 */
public final class DagValidator {

    /** Node ids end up inside an idempotency key, so they are limited to that key's safe characters. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    public static final int MAX_NODES = 50;

    public enum ErrorCode { EMPTY_GRAPH, TOO_MANY_NODES, INVALID_ID, DUPLICATE_ID, SELF_DEPENDENCY, DANGLING_EDGE, CYCLE }

    public record Error(ErrorCode code, String nodeId, String detail) { }

    /** {@code layers} is empty when the graph is invalid. Layer 0 holds the nodes with no dependencies. */
    public record Result(List<Error> errors, List<List<String>> layers) {
        public boolean valid() {
            return errors.isEmpty();
        }
    }

    private DagValidator() { }

    public static Result validate(List<GraphNode> nodes) {
        List<Error> errors = new ArrayList<>();
        if (nodes == null || nodes.isEmpty()) {
            errors.add(new Error(ErrorCode.EMPTY_GRAPH, null, "a graph needs at least one node"));
            return new Result(errors, List.of());
        }
        if (nodes.size() > MAX_NODES) {
            errors.add(new Error(ErrorCode.TOO_MANY_NODES, null, "at most " + MAX_NODES + " nodes"));
            return new Result(errors, List.of());
        }

        Map<String, GraphNode> byId = new LinkedHashMap<>();
        for (GraphNode n : nodes) {
            if (n.id() == null || !ID.matcher(n.id()).matches()) {
                errors.add(new Error(ErrorCode.INVALID_ID, n.id(), "id must match " + ID.pattern()));
            } else if (byId.putIfAbsent(n.id(), n) != null) {
                errors.add(new Error(ErrorCode.DUPLICATE_ID, n.id(), "id used more than once"));
            }
        }
        for (GraphNode n : byId.values()) {
            for (String dep : n.dependsOn()) {
                if (dep.equals(n.id())) {
                    errors.add(new Error(ErrorCode.SELF_DEPENDENCY, n.id(), "node depends on itself"));
                } else if (!byId.containsKey(dep)) {
                    errors.add(new Error(ErrorCode.DANGLING_EDGE, n.id(), "depends on unknown node " + dep));
                }
            }
        }
        if (!errors.isEmpty()) {
            return new Result(errors, List.of());
        }

        // Kahn's algorithm, one layer at a time. Whatever is left over at the end sits on a cycle.
        Map<String, Integer> waitingOn = new HashMap<>();
        for (GraphNode n : byId.values()) {
            waitingOn.put(n.id(), new HashSet<>(n.dependsOn()).size());
        }
        List<List<String>> layers = new ArrayList<>();
        Set<String> done = new HashSet<>();
        while (done.size() < byId.size()) {
            List<String> layer = new ArrayList<>();
            for (GraphNode n : byId.values()) {
                if (!done.contains(n.id()) && waitingOn.get(n.id()) == 0) {
                    layer.add(n.id());
                }
            }
            if (layer.isEmpty()) {
                List<String> stuck = byId.keySet().stream().filter(id -> !done.contains(id)).toList();
                errors.add(new Error(ErrorCode.CYCLE, stuck.get(0), "cycle among " + stuck));
                return new Result(errors, List.of());
            }
            done.addAll(layer);
            for (GraphNode n : byId.values()) {
                if (done.contains(n.id())) {
                    continue;
                }
                long cleared = new HashSet<>(n.dependsOn()).stream().filter(layer::contains).count();
                waitingOn.merge(n.id(), (int) -cleared, Integer::sum);
            }
            layers.add(List.copyOf(layer));
        }
        return new Result(List.of(), List.copyOf(layers));
    }
}
