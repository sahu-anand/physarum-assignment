package takehome.e1;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import takehome.e1.DagValidator.ErrorCode;

class DagValidatorTest {

    @Test
    void diamondIsValidAndComesBackInLayers() {
        var result = DagValidator.validate(List.of(
                GraphNode.of("a", "add the column"),
                GraphNode.of("b", "endpoint", "a"),
                GraphNode.of("c", "ui", "a"),
                GraphNode.of("d", "docs", "b", "c")));

        assertTrue(result.valid());
        assertEquals(List.of(List.of("a"), List.of("b", "c"), List.of("d")), result.layers());
    }

    @Test
    void twoNodeCycleIsRejected() {
        var result = DagValidator.validate(List.of(
                GraphNode.of("a", "x", "b"),
                GraphNode.of("b", "y", "a")));

        assertFalse(result.valid());
        assertEquals(ErrorCode.CYCLE, result.errors().get(0).code());
        assertTrue(result.layers().isEmpty());
    }

    @Test
    void longerCycleBehindAValidPrefixIsRejected() {
        var result = DagValidator.validate(List.of(
                GraphNode.of("root", "ok"),
                GraphNode.of("a", "x", "root", "c"),
                GraphNode.of("b", "y", "a"),
                GraphNode.of("c", "z", "b")));

        assertEquals(ErrorCode.CYCLE, result.errors().get(0).code());
    }

    @Test
    void dependencyOnUnknownNodeIsRejected() {
        var result = DagValidator.validate(List.of(GraphNode.of("b", "y", "missing")));

        assertEquals(ErrorCode.DANGLING_EDGE, result.errors().get(0).code());
        assertEquals("b", result.errors().get(0).nodeId());
    }

    @Test
    void duplicateIdIsRejected() {
        var result = DagValidator.validate(List.of(GraphNode.of("a", "x"), GraphNode.of("a", "again")));

        assertEquals(ErrorCode.DUPLICATE_ID, result.errors().get(0).code());
    }

    @Test
    void selfDependencyIsRejected() {
        var result = DagValidator.validate(List.of(GraphNode.of("a", "x", "a")));

        assertEquals(ErrorCode.SELF_DEPENDENCY, result.errors().get(0).code());
    }

    @Test
    void idThatWouldBreakTheIdempotencyKeyIsRejected() {
        var result = DagValidator.validate(List.of(GraphNode.of("a#1", "x")));

        assertEquals(ErrorCode.INVALID_ID, result.errors().get(0).code());
    }

    @Test
    void emptyAndOversizedGraphsAreRejected() {
        assertEquals(ErrorCode.EMPTY_GRAPH, DagValidator.validate(List.of()).errors().get(0).code());

        List<GraphNode> many = new ArrayList<>();
        for (int i = 0; i <= DagValidator.MAX_NODES; i++) {
            many.add(GraphNode.of("n" + i, "x"));
        }
        assertEquals(ErrorCode.TOO_MANY_NODES, DagValidator.validate(many).errors().get(0).code());
    }
}
