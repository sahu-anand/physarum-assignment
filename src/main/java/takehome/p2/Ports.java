package takehome.p2;

import java.util.List;

/**
 * The things a chat agent calls. In the agentic platform each one is a gateway
 * ({@code service/litellm_gateway}, {@code service/memory_gateway}, {@code service/retrieval_gateway})
 * or a tool. Keeping them as interfaces is what makes replay possible: the same pipeline can run
 * against the live services or against what a trace recorded.
 */
public final class Ports {

    private Ports() { }

    /** Either {@code text} (a final answer) or a request to call one tool. */
    public record LlmReply(String text, String toolName, String toolArgs, int inputTokens, int outputTokens) {
        public static LlmReply answer(String text) {
            return new LlmReply(text, null, null, 0, 0);
        }

        public static LlmReply callTool(String toolName, String toolArgs) {
            return new LlmReply(null, toolName, toolArgs, 0, 0);
        }

        public boolean wantsTool() {
            return toolName != null;
        }
    }

    public interface LlmGateway {
        LlmReply complete(String model, List<String> messages);
    }

    public interface MemoryGateway {
        List<String> history(String userId, String sessionId);

        void append(String userId, String sessionId, String userMessage, String answer);
    }

    public interface Retriever {
        /** Each line is "chunkId score text". */
        List<String> search(String query);
    }

    public interface Tool {
        String name();

        /** True if calling it changes something outside (sends, pays, writes). */
        boolean hasSideEffects();

        String call(String args);
    }
}
