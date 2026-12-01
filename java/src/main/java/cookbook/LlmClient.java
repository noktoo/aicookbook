package cookbook;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.function.Consumer;

/**
 * Minimal provider abstraction (see docs/porting-guide.md): completeJson = one call with native
 * structured output, chat = multi-turn conversation with optional tools.
 */
public interface LlmClient {

    JsonNode completeJson(String system, String user, String schemaName, JsonNode schema);

    Chat.Turn chat(String system, List<Chat.Message> messages, List<Chat.ToolDefinition> tools);

    /**
     * Embeddings for retrieval: OpenAI, Ollama, or the deterministic hash embedder. Anthropic has
     * none.
     */
    List<double[]> embed(List<String> texts);

    /**
     * The answer as text deltas, without tools: {@code onDelta} is called for each delta as it
     * arrives.
     */
    void streamText(String system, List<Chat.Message> messages, Consumer<String> onDelta);

    /**
     * Many independent completeJson calls through the provider's batch API (cheaper, results within
     * 24 h). Results come back in request order.
     */
    List<BatchItem> completeJsonBatch(List<BatchRequest> requests);

    record BatchRequest(
            String id, String system, String user, String schemaName, JsonNode schema) {}

    /** value or error (errored, expired, canceled, llm_error, missing, ...). */
    record BatchItem(String id, JsonNode value, String error) {}

    /**
     * completeJsonBatch for providers without a batch API (Ollama, mock): one call after the other.
     */
    static List<BatchItem> sequentialBatch(LlmClient llm, List<BatchRequest> requests) {
        List<BatchItem> out = new java.util.ArrayList<>();
        for (BatchRequest r : requests) {
            try {
                out.add(
                        new BatchItem(
                                r.id(),
                                llm.completeJson(r.system(), r.user(), r.schemaName(), r.schema()),
                                null));
            } catch (LlmException e) {
                out.add(new BatchItem(r.id(), null, e.code()));
            }
        }
        return out;
    }

    /** BATCH_POLL_SECONDS (default 10) and BATCH_TIMEOUT_SECONDS (default 24 h). */
    static java.time.Duration batchPoll() {
        return java.time.Duration.ofMillis(
                (long)
                        (Double.parseDouble(
                                        System.getenv().getOrDefault("BATCH_POLL_SECONDS", "10"))
                                * 1000));
    }

    static java.time.Duration batchTimeout() {
        return java.time.Duration.ofMillis(
                (long)
                        (Double.parseDouble(
                                        System.getenv()
                                                .getOrDefault("BATCH_TIMEOUT_SECONDS", "86400"))
                                * 1000));
    }

    /** The JSON text of one batch result, or an llm_error item when there is none. */
    static BatchItem parseBatchItem(String id, String text) {
        if (text == null || text.isEmpty()) return new BatchItem(id, null, "llm_error");
        try {
            return new BatchItem(id, Recipe.JSON.readTree(text), null);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return new BatchItem(id, null, "llm_error");
        }
    }

    default Chat.Turn chat(String system, List<Chat.Message> messages) {
        return chat(system, messages, List.of());
    }

    /** Typed helper: one structured call, mapped with snake_case naming. */
    default <T> T ask(Recipe recipe, String system, String user, String schemaName, Class<T> type) {
        return Recipe.JSON.convertValue(
                completeJson(system, user, schemaName, recipe.schema(schemaName)), type);
    }

    String DEFAULT_ANTHROPIC_MODEL = "claude-sonnet-5-5";
    String DEFAULT_OPENAI_MODEL = "gpt-5.4-mini";
    String DEFAULT_OLLAMA_MODEL = "qwen3:8b";
    String DEFAULT_OPENAI_EMBEDDING_MODEL = "text-embedding-3-small";
    String DEFAULT_OLLAMA_EMBEDDING_MODEL = "embeddinggemma";

    /** PROMPT_CACHE=off disables explicit prompt caching (Anthropic); on by default. */
    static boolean promptCacheEnabled() {
        String value = System.getenv().getOrDefault("PROMPT_CACHE", "on").toLowerCase();
        return !(value.equals("off") || value.equals("false") || value.equals("0"));
    }

    /** EMBEDDING_PROVIDER: openai | ollama | hash. EMBEDDING_MODEL overrides the model. */
    static Embedder createEmbedder(String provider) {
        return switch (provider.toLowerCase()) {
            case "openai" -> new OpenAILlmClient(DEFAULT_OPENAI_MODEL)::embed;
            case "ollama" -> new OllamaLlmClient(DEFAULT_OLLAMA_MODEL)::embed;
            case "hash" -> new HashEmbedder()::embed;
            default ->
                    throw new IllegalArgumentException(
                            "Unknown EMBEDDING_PROVIDER '"
                                    + provider
                                    + "' (use openai, ollama or hash)");
        };
    }

    static String embeddingModel(String fallback) {
        String configured = System.getenv("EMBEDDING_MODEL");
        return configured != null && !configured.isEmpty() ? configured : fallback;
    }

    static LlmClient create() {
        String provider = System.getenv().getOrDefault("LLM_PROVIDER", "anthropic").toLowerCase();
        String model = System.getenv("LLM_MODEL");
        LlmClient client =
                switch (provider) {
                    case "anthropic" ->
                            new AnthropicLlmClient(model != null ? model : DEFAULT_ANTHROPIC_MODEL);
                    case "openai" ->
                            new OpenAILlmClient(model != null ? model : DEFAULT_OPENAI_MODEL);
                    case "ollama" ->
                            new OllamaLlmClient(model != null ? model : DEFAULT_OLLAMA_MODEL);
                    default ->
                            throw new IllegalArgumentException(
                                    "Unknown LLM_PROVIDER '"
                                            + provider
                                            + "' (use anthropic, openai or ollama; mock is for"
                                            + " tests)");
                };
        // Embeddings: EMBEDDING_PROVIDER if set, else the chat provider; Anthropic has none, so it
        // falls back to OpenAI
        String configured = System.getenv("EMBEDDING_PROVIDER");
        String embeddingProvider =
                (configured != null && !configured.isEmpty()
                                ? configured
                                : provider.equals("anthropic") ? "openai" : provider)
                        .toLowerCase();
        return embeddingProvider.equals(provider)
                ? client
                : new WithEmbeddings(client, () -> createEmbedder(embeddingProvider));
    }

    /** Anything that can embed texts. */
    @FunctionalInterface
    interface Embedder {
        List<double[]> embed(List<String> texts);
    }
}
