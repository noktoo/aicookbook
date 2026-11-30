package cookbook;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Replays canned responses by schema name. An array is replayed item by item. Thread-safe. */
public final class MockLlmClient implements LlmClient {

    public record Call(String schemaName, String system, String user) {}

    private final Map<String, Deque<JsonNode>> queues = new HashMap<>();
    private final List<Call> calls = new CopyOnWriteArrayList<>();

    public MockLlmClient(JsonNode responses) {
        responses.properties().forEach(entry -> {
            Deque<JsonNode> queue = new ArrayDeque<>();
            if (entry.getValue().isArray()) entry.getValue().forEach(item -> queue.add(item.deepCopy()));
            else queue.add(entry.getValue().deepCopy());
            queues.put(entry.getKey(), queue);
        });
    }

    public List<Call> calls() {
        return Collections.unmodifiableList(calls);
    }

    @Override
    public synchronized JsonNode completeJson(String system, String user, String schemaName, JsonNode schema) {
        calls.add(new Call(schemaName, system, user));
        Deque<JsonNode> queue = queues.get(schemaName);
        if (queue == null || queue.isEmpty()) {
            throw new LlmException("mock: no (more) responses for schema '" + schemaName + "'");
        }
        return queue.poll();
    }
}
