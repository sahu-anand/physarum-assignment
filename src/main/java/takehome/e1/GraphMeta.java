package takehome.e1;

/**
 * One row per graph.
 *
 * @param channel where the graph came from. Always stamped, never defaulted: ABCA falls back
 *                to "linear" when this is missing, which would be wrong for an API graph.
 */
public record GraphMeta(String graphId, String ownerId, String repo, String defaultBranch, Gate gate, String channel) {

    /** What "the predecessor is finished" means for this graph. */
    public enum Gate {
        /** Task COMPLETED and its build did not fail. The dependent stacks on the predecessor's branch. */
        PR_OPENED,
        /** The predecessor's PR is merged. The dependent starts from the default branch. */
        MERGED
    }
}
