package cookbook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Checks the exact HTTP requests the Ollama adapter sends, against a local fake server. */
class OllamaTest {
    private static final String SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\",\"description\":\"ok\"}},\"required\":[\"ok\"],\"additionalProperties\":false}";

    private record Fake(HttpServer server, String url, List<String> paths, List<JsonNode> bodies)
            implements AutoCloseable {
        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static Fake fake(String responseBody) throws Exception {
        List<String> paths = new ArrayList<>();
        List<JsonNode> bodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    paths.add(exchange.getRequestURI().getPath());
                    bodies.add(Recipe.JSON.readTree(exchange.getRequestBody().readAllBytes()));
                    byte[] payload = responseBody.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("content-type", "application/json");
                    exchange.sendResponseHeaders(200, payload.length);
                    exchange.getResponseBody().write(payload);
                    exchange.close();
                });
        server.start();
        return new Fake(server, "http://127.0.0.1:" + server.getAddress().getPort(), paths, bodies);
    }

    private static JsonNode json(String text) throws Exception {
        return Recipe.JSON.readTree(text);
    }

    @Test
    void usesNativeChatWithFormatSchema() throws Exception {
        try (Fake api =
                fake(
                        "{\"model\":\"qwen3:8b\",\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"ok\\\":"
                            + " true}\"},\"done\":true,\"done_reason\":\"stop\"}")) {
            OllamaLlmClient llm = new OllamaLlmClient("qwen3:8b", api.url());
            assertEquals(
                    json("{\"ok\":true}"), llm.completeJson("sys", "hello", "probe", json(SCHEMA)));
            assertEquals("/api/chat", api.paths().get(0));
            assertEquals(
                    json(
                            "{\"model\":\"qwen3:8b\",\"stream\":false,\"format\":"
                                    + SCHEMA
                                    + ",\"messages\":[{\"role\":\"system\",\"content\":\"sys\"},{\"role\":\"user\",\"content\":\"hello\"}]}"),
                    api.bodies().get(0));
        }
    }

    @Test
    void chatMapsToolsAndToolResults() throws Exception {
        try (Fake api =
                fake(
                        "{\"model\":\"qwen3:8b\",\"done\":true,\"done_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"\","
                            + "\"tool_calls\":[{\"function\":{\"name\":\"get_order_status\",\"arguments\":{\"order_id\":\"A-1002\"}}}]}}")) {
            OllamaLlmClient llm =
                    new OllamaLlmClient(
                            "qwen3:8b",
                            api.url()
                                    .replace(
                                            "http://",
                                            "")); // OLLAMA_HOST may come without a scheme
            JsonNode inputSchema =
                    json(
                            "{\"type\":\"object\",\"properties\":{\"order_id\":{\"type\":\"string\"}},\"required\":[\"order_id\"],\"additionalProperties\":false}");
            List<Chat.ToolDefinition> tools =
                    List.of(
                            new Chat.ToolDefinition(
                                    "get_order_status", "Look up an order", inputSchema));
            List<Chat.Message> conversation =
                    List.of(
                            Chat.Message.user("Where is A-1001?"),
                            Chat.Message.assistantToolCalls(
                                    null,
                                    List.of(
                                            new Chat.ToolCall(
                                                    "call_1",
                                                    "get_order_status",
                                                    json("{\"order_id\":\"A-1001\"}")))),
                            Chat.Message.toolResult("call_1", "{\"status\":\"shipped\"}"));

            Chat.Turn turn = llm.chat("sys", conversation, tools);

            assertNull(turn.text());
            assertEquals(
                    List.of(
                            new Chat.ToolCall(
                                    "ollama_call_1",
                                    "get_order_status",
                                    json("{\"order_id\":\"A-1002\"}"))),
                    turn.toolCalls());
            JsonNode body = api.bodies().get(0);
            assertEquals(
                    json(
                            "[{\"type\":\"function\",\"function\":{\"name\":\"get_order_status\",\"description\":\"Look"
                                + " up an order\",\"parameters\":"
                                    + inputSchema
                                    + "}}]"),
                    body.get("tools"));
            assertEquals(
                    json(
                            "[{\"role\":\"system\",\"content\":\"sys\"},{\"role\":\"user\",\"content\":\"Where"
                                + " is A-1001?\"},"
                                + "{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":[{\"function\":{\"name\":\"get_order_status\",\"arguments\":{\"order_id\":\"A-1001\"}}}]},"
                                + "{\"role\":\"tool\",\"content\":\"{\\\"status\\\":\\\"shipped\\\"}\",\"tool_name\":\"get_order_status\"}]"),
                    body.get("messages"));
        }
    }

    @Test
    void unreachableIsAClearError() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        OllamaLlmClient llm = new OllamaLlmClient("qwen3:8b", "http://127.0.0.1:" + port);
        LlmException error =
                assertThrows(
                        LlmException.class,
                        () -> llm.completeJson("sys", "hi", "probe", json(SCHEMA)));
        assertEquals("unreachable", error.code());
        assertTrue(error.getMessage().contains("ollama serve"));
    }

    @Test
    void embeddingsUseApiEmbed() throws Exception {
        try (Fake api = fake("{\"model\":\"embeddinggemma\",\"embeddings\":[[0.6,0.8],[1,0]]}")) {
            List<double[]> vectors =
                    new OllamaLlmClient("qwen3:8b", api.url()).embed(List.of("a", "b"));
            assertTrue(java.util.Arrays.equals(new double[] {0.6, 0.8}, vectors.get(0)));
            assertTrue(java.util.Arrays.equals(new double[] {1.0, 0.0}, vectors.get(1)));
            assertEquals("/api/embed", api.paths().get(0));
            assertEquals(
                    json("{\"model\":\"embeddinggemma\",\"input\":[\"a\",\"b\"]}"),
                    api.bodies().get(0));
        }
    }

    @Test
    void streamTextReadsNdjson() throws Exception {
        String ndjson =
                "{\"message\":{\"role\":\"assistant\",\"content\":\"Hel\"},\"done\":false}\n"
                    + "{\"message\":{\"role\":\"assistant\",\"content\":\"lo\"},\"done\":false}\n"
                    + "{\"message\":{\"role\":\"assistant\",\"content\":\"\"},\"done\":true,\"prompt_eval_count\":4,\"eval_count\":2}\n";
        try (Fake api = fake(ndjson)) {
            List<String> deltas = new ArrayList<>();
            new OllamaLlmClient("qwen3:8b", api.url())
                    .streamText("sys", List.of(Chat.Message.user("hi")), deltas::add);
            assertEquals(List.of("Hel", "lo"), deltas);
            assertEquals(
                    json(
                            "{\"model\":\"qwen3:8b\",\"stream\":true,\"messages\":[{\"role\":\"system\",\"content\":\"sys\"},{\"role\":\"user\",\"content\":\"hi\"}]}"),
                    api.bodies().get(0));
        }
    }
}
