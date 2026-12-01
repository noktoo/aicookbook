package cookbook;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/**
 * Minimal provider abstraction (see docs/porting-guide.md):
 * completeJson = one call with native structured output, chat = multi-turn conversation with optional tools.
 */
public interface LlmClient {

    JsonNode completeJson(String system, String user, String schemaName, JsonNode schema);

    Chat.Turn chat(String system, List<Chat.Message> messages, List<Chat.ToolDefinition> tools);

    default Chat.Turn chat(String system, List<Chat.Message> messages) {
        return chat(system, messages, List.of());
    }

    /** Typed helper: one structured call, mapped with snake_case naming. */
    default <T> T ask(Recipe recipe, String system, String user, String schemaName, Class<T> type) {
        return Recipe.JSON.convertValue(completeJson(system, user, schemaName, recipe.schema(schemaName)), type);
    }

    String DEFAULT_ANTHROPIC_MODEL = "claude-sonnet-5-5";
    String DEFAULT_OPENAI_MODEL = "gpt-5.4-mini";
    String DEFAULT_OLLAMA_MODEL = "qwen3:8b";

    static LlmClient create() {
        String provider = System.getenv().getOrDefault("LLM_PROVIDER", "anthropic").toLowerCase();
        String model = System.getenv("LLM_MODEL");
        return switch (provider) {
            case "anthropic" -> new AnthropicLlmClient(model != null ? model : DEFAULT_ANTHROPIC_MODEL);
            case "openai" -> new OpenAILlmClient(model != null ? model : DEFAULT_OPENAI_MODEL);
            case "ollama" -> new OllamaLlmClient(model != null ? model : DEFAULT_OLLAMA_MODEL);
            default -> throw new IllegalArgumentException(
                    "Unknown LLM_PROVIDER '" + provider + "' (use anthropic, openai or ollama; mock is for tests)");
        };
    }
}
