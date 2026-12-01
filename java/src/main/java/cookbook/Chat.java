package cookbook;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * Provider-neutral chat types used by {@link LlmClient#chat}. Field names map to snake_case JSON.
 */
public final class Chat {
    private Chat() {}

    public record ToolCall(String id, String name, JsonNode arguments) {}

    /** User/assistant text, assistant tool calls, or a tool result. */
    public record Message(
            String role,
            String content,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<ToolCall> toolCalls,
            @JsonInclude(JsonInclude.Include.NON_NULL) String toolCallId) {

        public static Message user(String content) {
            return new Message("user", content, null, null);
        }

        public static Message assistant(String content) {
            return new Message("assistant", content, null, null);
        }

        public static Message assistantToolCalls(String content, List<ToolCall> calls) {
            return new Message("assistant", content, calls, null);
        }

        public static Message toolResult(String toolCallId, String content) {
            return new Message("tool", content, null, toolCallId);
        }

        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }

    public record Turn(String text, List<ToolCall> toolCalls) {}

    public record ToolDefinition(String name, String description, JsonNode inputSchema) {}
}
