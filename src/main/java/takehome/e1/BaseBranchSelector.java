package takehome.e1;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Picks the branch a node's task starts from. Same rule as ABCA's {@code selectBaseBranch}
 * in {@code cdk/src/handlers/shared/orchestration-base-branch.ts}:
 *
 * <ul>
 *   <li>no predecessors: the default branch</li>
 *   <li>one predecessor: stack on its branch</li>
 *   <li>several: start from the default branch and merge every predecessor branch in</li>
 * </ul>
 *
 * <p>One deliberate difference. When a predecessor has no usable branch, ABCA drops it and falls
 * back to the default branch, so the dependent silently runs without the code it depends on.
 * Here that case is an error and the node fails with a reason.
 */
public final class BaseBranchSelector {

    public record BaseBranch(String baseBranch, List<String> mergeBranches) { }

    public static final class MissingBranchException extends RuntimeException {
        public MissingBranchException(String nodeId, String predecessorId) {
            super("predecessor " + predecessorId + " of " + nodeId + " has no branch to start from");
        }
    }

    private BaseBranchSelector() { }

    public static BaseBranch select(NodeRow node, Map<String, NodeRow> byId, GraphMeta meta) {
        // With the MERGED gate the predecessor's code is already on the default branch.
        if (meta.gate() == GraphMeta.Gate.MERGED || node.dependsOn().isEmpty()) {
            return new BaseBranch(meta.defaultBranch(), List.of());
        }
        List<String> branches = new ArrayList<>();
        for (String dep : node.dependsOn()) {
            String branch = byId.get(dep).branch();
            if (branch == null || branch.isBlank()) {
                throw new MissingBranchException(node.nodeId(), dep);
            }
            if (!branches.contains(branch)) {
                branches.add(branch);
            }
        }
        if (branches.size() == 1) {
            return new BaseBranch(branches.get(0), List.of());
        }
        return new BaseBranch(meta.defaultBranch(), List.copyOf(branches));
    }
}
