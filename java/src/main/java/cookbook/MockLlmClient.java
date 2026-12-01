package cookbook;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Replays canned responses: by schema name for completeJson, under "chat" for chat. An array is
 * replayed item by item. An item {"$error": code} throws LlmException(code); overloaded,
 * rate_limited and timeout are retryable. Thread-safe.
 */
public final class MockLlmClient implements LlmClient {

    public record Call(String schemaName, String system, String user) {}

    private final Map<String, Deque<JsonNode>> queues = new HashMap<>();
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final List<List<Chat.Message>> chatCalls = new CopyOnWriteArrayList<>();

    public MockLlmClient(JsonNode responses) {
        responses
                .properties()
                .forEach(
                        entry -> {
                            Deque<JsonNode> queue = new ArrayDeque<>();
                            if (entry.getValue().isArray())
                                entry.getValue().forEach(item -> queue.add(item.deepCopy()));
                            else queue.add(entry.getValue().deepCopy());
                            queues.put(entry.getKey(), queue);
                        });
    }

    public List<Call> calls() {
        return Collections.unmodifiableList(calls);
    }

    public List<List<Chat.Message>> chatCalls() {
        return Collections.unmodifiableList(chatCalls);
    }

    private synchronized JsonNode next(String key) {
        Deque<JsonNode> queue = queues.get(key);
        if (queue == null || queue.isEmpty())
            throw new LlmException("mock: no (more) responses for '" + key + "'");
        JsonNode item = queue.poll();
        if (item.isObject() && item.has("$error")) {
            String code = item.get("$error").asText();
            throw new LlmException(
                    "mock error: " + code, code, LlmException.RETRYABLE_CODES.contains(code));
        }
        return item;
    }

    @Override
    public JsonNode completeJson(String system, String user, String schemaName, JsonNode schema) {
        calls.add(new Call(schemaName, system, user));
        return next(schemaName);
    }

    @Override
    public Chat.Turn chat(
            String system, List<Chat.Message> messages, List<Chat.ToolDefinition> tools) {
        calls.add(new Call("chat", system, messages.toString()));
        chatCalls.add(List.copyOf(messages));
        return Recipe.JSON.convertValue(next("chat"), Chat.Turn.class);
    }

    /**
     * Replays like completeJson, request by request (so batch and non-batch runs share fixtures).
     */
    @Override
    public List<BatchItem> completeJsonBatch(List<BatchRequest> requests) {
        return LlmClient.sequentialBatch(this, requests);
    }

    /** Replays mock.stream: one array of text chunks per call. */
    @Override
    public void streamText(String system, List<Chat.Message> messages, Consumer<String> onDelta) {
        calls.add(new Call("stream", system, messages.toString()));
        chatCalls.add(List.copyOf(messages));
        next("stream").forEach(chunk -> onDelta.accept(chunk.asText()));
    }

    /** Always the hash embedder: fixtures stay small and deterministic. */
    @Override
    public List<double[]> embed(List<String> texts) {
        calls.add(new Call("embed", "", String.join("\n", texts)));
        return new HashEmbedder().embed(texts);
    }
}
