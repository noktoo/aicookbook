package cookbook;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Chat and structured output from one provider, embeddings from another (created on first use). */
public final class WithEmbeddings implements LlmClient {
    private final LlmClient llm;
    private final Supplier<Embedder> makeEmbedder;
    private Embedder embedder;

    public WithEmbeddings(LlmClient llm, Supplier<Embedder> makeEmbedder) {
        this.llm = llm;
        this.makeEmbedder = makeEmbedder;
    }

    @Override
    public JsonNode completeJson(String system, String user, String schemaName, JsonNode schema) {
        return llm.completeJson(system, user, schemaName, schema);
    }

    @Override
    public Chat.Turn chat(
            String system, List<Chat.Message> messages, List<Chat.ToolDefinition> tools) {
        return llm.chat(system, messages, tools);
    }

    @Override
    public void streamText(String system, List<Chat.Message> messages, Consumer<String> onDelta) {
        llm.streamText(system, messages, onDelta);
    }

    @Override
    public List<BatchItem> completeJsonBatch(List<BatchRequest> requests) {
        return llm.completeJsonBatch(requests);
    }

    @Override
    public synchronized List<double[]> embed(List<String> texts) {
        if (embedder == null) embedder = makeEmbedder.get();
        return embedder.embed(texts);
    }
}
