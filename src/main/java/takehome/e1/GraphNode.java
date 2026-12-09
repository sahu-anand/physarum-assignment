package takehome.e1;

import java.util.List;

/** One task in a submitted graph. {@code dependsOn} lists the ids of the nodes that must succeed first. */
public record GraphNode(String id, String description, List<String> dependsOn) {

    public GraphNode {
        dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
    }

    public static GraphNode of(String id, String description, String... dependsOn) {
        return new GraphNode(id, description, List.of(dependsOn));
    }
}
