package cookbook;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Local models via Ollama's native /api/chat: JSON schema in "format", function tools. Plain HTTP,
 * no SDK.
 */
public final class OllamaLlmClient implements LlmClient {

    public static final String DEFAULT_HOST = "http://localhost:11434";
    private static final Logger LOG = Logger.getLogger(OllamaLlmClient.class.getName());
    private static final Duration TIMEOUT = Duration.ofMinutes(5);

    private final String model;
    private final String host;
    private final String apiKey =
            System.getenv("OLLAMA_API_KEY"); // only for ollama.com, a local server needs none
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final AtomicInteger callIds = new AtomicInteger();
    // OLLAMA_THINK: unset = model default, true/false, or a model-defined level such as "low"
    private final String think = System.getenv("OLLAMA_THINK");

    public OllamaLlmClient(String model) {
        this(model, System.getenv("OLLAMA_HOST"));
    }

    public OllamaLlmClient(String model, String host) {
        this.model = model;
        String raw = (host == null || host.isEmpty() ? DEFAULT_HOST : host).replaceAll("/+$", "");
        this.host = raw.startsWith("http://") || raw.startsWith("https://") ? raw : "http://" + raw;
    }

    @Override
    public JsonNode completeJson(String system, String user, String schemaName, JsonNode schema) {
        LOG.info(() -> "ollama " + model + " -> " + schemaName);
        ObjectNode body = Recipe.JSON.createObjectNode().put("model", model);
        ArrayNode messages = body.putArray("messages");
        messages.add(text("system", system));
        messages.add(text("user", user));
        body.set("format", schema);
        body.put("stream", false);
        JsonNode message =
                Telemetry.observe(
                        "ollama",
                        model,
                        "chat",
                        schemaName,
                        usage -> post(body, schemaName, usage));
        String content = message.path("content").asText("");
        if (content.isEmpty()) throw new LlmException(schemaName + ": empty output");
        try {
            return Recipe.JSON.readTree(content);
        } catch (JsonProcessingException e) {
            throw new LlmException(schemaName + ": output is not JSON");
        }
    }

    @Override
    public Chat.Turn chat(
            String system, List<Chat.Message> messages, List<Chat.ToolDefinition> tools) {
        LOG.info(() -> "ollama " + model + " -> chat (" + messages.size() + " messages)");
        ObjectNode body = Recipe.JSON.createObjectNode().put("model", model);
        ArrayNode all = body.putArray("messages");
        all.add(text("system", system));
        toOllama(messages).forEach(all::add);
        body.put("stream", false);
        if (tools != null && !tools.isEmpty()) {
            ArrayNode list = body.putArray("tools");
            for (Chat.ToolDefinition t : tools) {
                ObjectNode function =
                        list.addObject().put("type", "function").putObject("function");
                function.put("name", t.name())
                        .put("description", t.description())
                        .set("parameters", t.inputSchema());
            }
        }
        JsonNode message =
                Telemetry.observe(
                        "ollama", model, "chat", null, usage -> post(body, "chat", usage));
        List<Chat.ToolCall> calls = new ArrayList<>();
        for (JsonNode call : message.path("tool_calls")) {
            // Ollama's tool calls carry no id; the neutral format needs one to pair results with
            // calls
            JsonNode function = call.path("function");
            JsonNode arguments = function.path("arguments");
            if (arguments.isTextual()) {
                try {
                    arguments = Recipe.JSON.readTree(arguments.asText());
                } catch (JsonProcessingException e) {
                    throw new LlmException("chat: tool arguments are not JSON");
                }
            } else if (arguments.isMissingNode() || arguments.isNull()) {
                arguments = Recipe.JSON.createObjectNode();
            }
            calls.add(
                    new Chat.ToolCall(
                            "ollama_call_" + callIds.incrementAndGet(),
                            function.path("name").asText(),
                            arguments));
        }
        String content = message.path("content").asText("");
        return new Chat.Turn(content.isEmpty() ? null : content, calls);
    }

    /** No batch API; local models cost nothing per token anyway. */
    @Override
    public List<BatchItem> completeJsonBatch(List<BatchRequest> requests) {
        return LlmClient.sequentialBatch(this, requests);
    }

    @Override
    public void streamText(String system, List<Chat.Message> messages, Consumer<String> onDelta) {
        LOG.info(() -> "ollama " + model + " -> stream (" + messages.size() + " messages)");
        ObjectNode body = Recipe.JSON.createObjectNode().put("model", model);
        ArrayNode all = body.putArray("messages");
        all.add(text("system", system));
        toOllama(messages).forEach(all::add);
        body.put("stream", true);
        applyThink(body);
        Telemetry.observe(
                "ollama",
                model,
                "chat",
                null,
                usage -> {
                    // NDJSON: one JSON object per line, the last one has done: true and the token
                    // counts
                    HttpResponse<Stream<String>> response =
                            send(
                                    "/api/chat",
                                    body,
                                    "stream",
                                    model,
                                    HttpResponse.BodyHandlers.ofLines());
                    try (Stream<String> lines = response.body()) {
                        lines.filter(line -> !line.isBlank())
                                .forEach(
                                        line -> {
                                            JsonNode chunk;
                                            try {
                                                chunk = Recipe.JSON.readTree(line);
                                            } catch (JsonProcessingException e) {
                                                throw new LlmException(
                                                        "stream: Ollama answered with invalid"
                                                                + " JSON");
                                            }
                                            if (chunk.hasNonNull("error"))
                                                throw new LlmException(
                                                        "Ollama: " + chunk.get("error").asText(),
                                                        "stream_error",
                                                        false);
                                            String content =
                                                    chunk.path("message")
                                                            .path("content")
                                                            .asText("");
                                            if (!content.isEmpty()) onDelta.accept(content);
                                            if (chunk.path("done").asBoolean(false)) {
                                                usage.set(
                                                        chunk.has("prompt_eval_count")
                                                                ? chunk.get("prompt_eval_count")
                                                                        .asLong()
                                                                : null,
                                                        chunk.has("eval_count")
                                                                ? chunk.get("eval_count").asLong()
                                                                : null);
                                            }
                                        });
                    }
                    return null;
                });
    }

    private static ObjectNode text(String role, String content) {
        return Recipe.JSON
                .createObjectNode()
                .put("role", role)
                .put("content", content == null ? "" : content);
    }

    /**
     * Neutral messages -> Ollama: tool calls as {function: {name, arguments}}, tool results carry
     * the tool's name.
     */
    static List<ObjectNode> toOllama(List<Chat.Message> messages) {
        List<ObjectNode> out = new ArrayList<>();
        Map<String, String> names = new HashMap<>();
        for (Chat.Message m : messages) {
            if (m.role().equals("tool")) {
                out.add(
                        text("tool", m.content())
                                .put("tool_name", names.getOrDefault(m.toolCallId(), "")));
            } else if (m.hasToolCalls()) {
                names = new HashMap<>();
                ObjectNode message = text("assistant", m.content());
                ArrayNode calls = message.putArray("tool_calls");
                for (Chat.ToolCall c : m.toolCalls()) {
                    names.put(c.id(), c.name());
                    calls.addObject()
                            .putObject("function")
                            .put("name", c.name())
                            .set("arguments", c.arguments());
                }
                out.add(message);
            } else {
                out.add(text(m.role(), m.content()));
            }
        }
        return out;
    }

    @Override
    public List<double[]> embed(List<String> texts) {
        String embeddingModel = LlmClient.embeddingModel(DEFAULT_OLLAMA_EMBEDDING_MODEL);
        LOG.info(() -> "ollama " + embeddingModel + " -> embed (" + texts.size() + " texts)");
        ObjectNode body = Recipe.JSON.createObjectNode().put("model", embeddingModel);
        ArrayNode input = body.putArray("input");
        texts.forEach(input::add);
        List<double[]> vectors = new ArrayList<>();
        JsonNode payload =
                Telemetry.observe(
                        "ollama",
                        embeddingModel,
                        "embeddings",
                        null,
                        usage -> {
                            JsonNode p = request("/api/embed", body, "embed", embeddingModel);
                            usage.set(
                                    p.has("prompt_eval_count")
                                            ? p.get("prompt_eval_count").asLong()
                                            : null,
                                    0L);
                            return p;
                        });
        for (JsonNode vector : payload.path("embeddings")) {
            double[] v = new double[vector.size()];
            for (int i = 0; i < v.length; i++) v[i] = vector.get(i).asDouble();
            vectors.add(v);
        }
        return vectors;
    }

    private void applyThink(ObjectNode body) {
        if (think != null && !think.isEmpty()) {
            switch (think.toLowerCase()) {
                case "true" -> body.put("think", true);
                case "false" -> body.put("think", false);
                default -> body.put("think", think);
            }
        }
    }

    private JsonNode post(ObjectNode body, String what, Telemetry.Usage usage) {
        applyThink(body);
        JsonNode payload = request("/api/chat", body, what, model);
        usage.set(
                payload.has("prompt_eval_count") ? payload.get("prompt_eval_count").asLong() : null,
                payload.has("eval_count") ? payload.get("eval_count").asLong() : null);
        if ("length".equals(payload.path("done_reason").asText())) {
            throw new LlmException(what + ": output hit the length limit", "max_tokens", false);
        }
        return payload.path("message");
    }

    private JsonNode request(String path, ObjectNode body, String what, String modelName) {
        HttpResponse<String> response =
                send(path, body, what, modelName, HttpResponse.BodyHandlers.ofString());
        try {
            return Recipe.JSON.readTree(response.body());
        } catch (JsonProcessingException e) {
            throw new LlmException(what + ": Ollama answered with invalid JSON");
        }
    }

    /** POST with the given body handler; HTTP and connection errors become LlmException. */
    private <T> HttpResponse<T> send(
            String path,
            ObjectNode body,
            String what,
            String modelName,
            HttpResponse.BodyHandler<T> handler) {
        HttpRequest.Builder request =
                HttpRequest.newBuilder(URI.create(host + path))
                        .timeout(TIMEOUT)
                        .header("content-type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (apiKey != null && !apiKey.isEmpty())
            request.header("authorization", "Bearer " + apiKey);
        HttpResponse<T> response;
        try {
            response = http.send(request.build(), handler);
        } catch (HttpTimeoutException e) {
            throw new LlmException(what + ": Ollama timed out", "timeout", true);
        } catch (ConnectException e) {
            throw new LlmException(
                    "Ollama not reachable at " + host + " (is `ollama serve` running?)",
                    "unreachable",
                    false);
        } catch (IOException e) {
            throw new LlmException(
                    "Ollama request failed: " + e.getMessage(), "unreachable", false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException(what + ": interrupted");
        }
        if (response.statusCode() >= 300) {
            String text =
                    response.body() instanceof Stream<?> lines
                            ? lines.map(String::valueOf).collect(Collectors.joining("\n"))
                            : String.valueOf(response.body());
            throw httpError(response.statusCode(), text, modelName);
        }
        return response;
    }

    private static LlmException httpError(int status, String text, String model) {
        String detail = text;
        try {
            detail = Recipe.JSON.readTree(text).path("error").asText(text);
        } catch (JsonProcessingException e) {
            // not JSON: keep the raw text
        }
        if (status == 404)
            return new LlmException(
                    "Ollama: " + detail + " (try `ollama pull " + model + "`)",
                    "model_not_found",
                    false);
        if (status == 429) return new LlmException("Ollama: " + detail, "rate_limited", true);
        if (status >= 500) return new LlmException("Ollama: " + detail, "overloaded", true);
        return new LlmException("Ollama: HTTP " + status + ": " + detail, "http_" + status, false);
    }
}
