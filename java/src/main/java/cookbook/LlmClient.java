package cookbook;

import com.fasterxml.jackson.databind.JsonNode;

/** Minimal provider abstraction: one method that returns schema-conform JSON. */
public interface LlmClient {

    JsonNode completeJson(String system, String user, String schemaName, JsonNode schema);

    /** Typed helper: one structured call, mapped with snake_case naming. */
    default <T> T ask(Recipe recipe, String system, String user, String schemaName, Class<T> type) {
        return Recipe.JSON.convertValue(completeJson(system, user, schemaName, recipe.schema(schemaName)), type);
    }

    String DEFAULT_ANTHROPIC_MODEL = "claude-sonnet-5-5";
    String DEFAULT_OPENAI_MODEL = "gpt-5.4-mini";

    static LlmClient create() {
        String provider = System.getenv().getOrDefault("LLM_PROVIDER", "anthropic").toLowerCase();
        String model = System.getenv("LLM_MODEL");
        return switch (provider) {
            case "anthropic" -> new AnthropicLlmClient(model != null ? model : DEFAULT_ANTHROPIC_MODEL);
            case "openai" -> new OpenAILlmClient(model != null ? model : DEFAULT_OPENAI_MODEL);
            default -> throw new IllegalArgumentException(
                    "Unknown LLM_PROVIDER '" + provider + "' (use anthropic or openai; mock is for tests)");
        };
    }
}
