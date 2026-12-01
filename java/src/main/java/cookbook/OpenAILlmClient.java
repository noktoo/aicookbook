package cookbook;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonValue;
import com.openai.core.http.HttpResponse;
import com.openai.core.http.StreamResponse;
import com.openai.models.batches.Batch;
import com.openai.models.batches.BatchCreateParams;
import com.openai.models.embeddings.CreateEmbeddingResponse;
import com.openai.models.embeddings.Embedding;
import com.openai.models.embeddings.EmbeddingCreateParams;
import com.openai.models.files.FileCreateParams;
import com.openai.models.files.FileObject;
import com.openai.models.files.FilePurpose;
import com.openai.models.responses.EasyInputMessage;
import com.openai.models.responses.FunctionTool;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseFormatTextJsonSchemaConfig;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseStreamEvent;
import com.openai.models.responses.ResponseTextConfig;
import com.openai.models.responses.ResponseUsage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/** OpenAI via the Responses API with strict JSON schema output. */
public final class OpenAILlmClient implements LlmClient {

    private static final Logger LOG = Logger.getLogger(OpenAILlmClient.class.getName());

    private final OpenAIClient client;
    private final String model;

    public OpenAILlmClient(String model) {
        this(model, OpenAIOkHttpClient.fromEnv()); // reads OPENAI_API_KEY
    }

    public OpenAILlmClient(String model, OpenAIClient client) {
        this.model = model;
        this.client = client;
    }

    @Override
    public JsonNode completeJson(String system, String user, String schemaName, JsonNode schema) {
        LOG.info(() -> "openai " + model + " -> " + schemaName);

        ResponseFormatTextJsonSchemaConfig.Schema.Builder schemaBuilder =
                ResponseFormatTextJsonSchemaConfig.Schema.builder();
        schema.properties()
                .forEach(
                        field ->
                                schemaBuilder.putAdditionalProperty(
                                        field.getKey(),
                                        JsonValue.from(
                                                Recipe.JSON.convertValue(
                                                        field.getValue(), Object.class))));

        Response response =
                Telemetry.observe(
                        "openai",
                        model,
                        "chat",
                        schemaName,
                        usage -> {
                            Response r =
                                    client.responses()
                                            .create(
                                                    ResponseCreateParams.builder()
                                                            .model(model)
                                                            .instructions(system)
                                                            .input(user)
                                                            .text(
                                                                    ResponseTextConfig.builder()
                                                                            .format(
                                                                                    ResponseFormatTextJsonSchemaConfig
                                                                                            .builder()
                                                                                            .name(
                                                                                                    schemaName)
                                                                                            .schema(
                                                                                                    schemaBuilder
                                                                                                            .build())
                                                                                            .strict(
                                                                                                    true)
                                                                                            .build())
                                                                            .build())
                                                            .build());
                            setUsage(usage, r.usage().orElse(null));
                            return r;
                        });

        // The Java SDK has no output_text helper: collect the text parts of all output messages
        String text =
                response.output().stream()
                        .flatMap(item -> item.message().stream())
                        .flatMap(message -> message.content().stream())
                        .flatMap(content -> content.outputText().stream())
                        .map(outputText -> outputText.text())
                        .collect(Collectors.joining());
        if (text.isEmpty())
            throw new LlmException(
                    schemaName + ": empty output (status=" + response.status() + ")");
        try {
            return Recipe.JSON.readTree(text);
        } catch (JsonProcessingException e) {
            throw new LlmException(schemaName + ": invalid JSON: " + e.getOriginalMessage());
        }
    }

    @Override
    public Chat.Turn chat(
            String system, List<Chat.Message> messages, List<Chat.ToolDefinition> tools) {
        LOG.info(() -> "openai " + model + " -> chat (" + messages.size() + " messages)");
        ResponseCreateParams.Builder params =
                ResponseCreateParams.builder()
                        .model(model)
                        .instructions(system)
                        .inputOfResponse(toOpenAI(messages));
        for (Chat.ToolDefinition tool : tools == null ? List.<Chat.ToolDefinition>of() : tools) {
            FunctionTool.Parameters.Builder parameters = FunctionTool.Parameters.builder();
            tool.inputSchema()
                    .properties()
                    .forEach(
                            field ->
                                    parameters.putAdditionalProperty(
                                            field.getKey(),
                                            JsonValue.from(
                                                    Recipe.JSON.convertValue(
                                                            field.getValue(), Object.class))));
            params.addTool(
                    FunctionTool.builder()
                            .name(tool.name())
                            .description(tool.description())
                            .parameters(parameters.build())
                            .strict(true)
                            .build());
        }

        Response response =
                Telemetry.observe(
                        "openai",
                        model,
                        "chat",
                        null,
                        usage -> {
                            Response r = client.responses().create(params.build());
                            setUsage(usage, r.usage().orElse(null));
                            return r;
                        });
        List<Chat.ToolCall> calls = new ArrayList<>();
        for (ResponseOutputItem item : response.output()) {
            if (!item.isFunctionCall()) continue;
            ResponseFunctionToolCall call = item.asFunctionCall();
            try {
                calls.add(
                        new Chat.ToolCall(
                                call.callId(),
                                call.name(),
                                Recipe.JSON.readTree(call.arguments())));
            } catch (JsonProcessingException e) {
                throw new LlmException("chat: invalid tool arguments: " + e.getOriginalMessage());
            }
        }
        String text =
                response.output().stream()
                        .flatMap(item -> item.message().stream())
                        .flatMap(message -> message.content().stream())
                        .flatMap(content -> content.outputText().stream())
                        .map(outputText -> outputText.text())
                        .collect(Collectors.joining());
        return new Chat.Turn(text.isEmpty() ? null : text, calls);
    }

    /** OpenAI caches long prompt prefixes automatically; cached tokens are part of the input. */
    private static void setUsage(Telemetry.Usage usage, ResponseUsage u) {
        if (u == null) return;
        Long cached;
        try {
            cached = u.inputTokensDetails().cachedTokens();
        } catch (RuntimeException missing) { // older responses and fakes may omit the details
            cached = null;
        }
        usage.set(u.inputTokens(), u.outputTokens(), cached, null);
    }

    /** Neutral messages -> Responses API items (function_call / function_call_output). */
    /**
     * Batch API: a JSONL file of /v1/responses requests, one batch, polled, output file matched by
     * custom_id.
     */
    @Override
    public List<BatchItem> completeJsonBatch(List<BatchRequest> requests) {
        String schemaName = requests.isEmpty() ? "" : requests.get(0).schemaName();
        LOG.info(
                () ->
                        "openai "
                                + model
                                + " -> batch of "
                                + requests.size()
                                + " ("
                                + schemaName
                                + ")");
        StringBuilder jsonl = new StringBuilder();
        for (int i = 0; i < requests.size(); i++) {
            BatchRequest r = requests.get(i);
            ObjectNode line =
                    Recipe.JSON
                            .createObjectNode()
                            .put("custom_id", "r" + i)
                            .put("method", "POST")
                            .put("url", "/v1/responses");
            ObjectNode body =
                    line.putObject("body")
                            .put("model", model)
                            .put("instructions", r.system())
                            .put("input", r.user());
            body.putObject("text")
                    .putObject("format")
                    .put("type", "json_schema")
                    .put("name", r.schemaName())
                    .put("strict", true)
                    .set("schema", r.schema());
            jsonl.append(line.toString()).append('\n');
        }
        String[] status = {""};
        Map<String, BatchItem> found =
                Telemetry.observe(
                        "openai",
                        model,
                        "chat",
                        "batch:" + schemaName,
                        usage -> {
                            FileObject upload =
                                    client.files()
                                            .create(
                                                    FileCreateParams.builder()
                                                            .file(
                                                                    jsonl.toString()
                                                                            .getBytes(
                                                                                    StandardCharsets
                                                                                            .UTF_8))
                                                            .purpose(FilePurpose.BATCH)
                                                            .build());
                            Batch batch =
                                    client.batches()
                                            .create(
                                                    BatchCreateParams.builder()
                                                            .inputFileId(upload.id())
                                                            .endpoint(
                                                                    BatchCreateParams.Endpoint
                                                                            .V1_RESPONSES)
                                                            .completionWindow(
                                                                    BatchCreateParams
                                                                            .CompletionWindow._24H)
                                                            .build());
                            long deadline = System.nanoTime() + LlmClient.batchTimeout().toNanos();
                            while (!List.of("completed", "failed", "expired", "cancelled")
                                    .contains(batch.status().toString())) {
                                if (System.nanoTime() > deadline)
                                    throw new LlmException(
                                            "batch " + batch.id() + " did not finish in time",
                                            "timeout",
                                            false);
                                try {
                                    Thread.sleep(LlmClient.batchPoll());
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new LlmException("batch polling interrupted");
                                }
                                batch = client.batches().retrieve(batch.id());
                            }
                            status[0] = batch.status().toString();
                            Map<String, BatchItem> results = new HashMap<>();
                            long[] totals = new long[3];
                            for (Optional<String> fileId :
                                    List.of(batch.outputFileId(), batch.errorFileId())) {
                                if (fileId.isEmpty()) continue;
                                String content;
                                try (HttpResponse response = client.files().content(fileId.get())) {
                                    content =
                                            new String(
                                                    response.body().readAllBytes(),
                                                    StandardCharsets.UTF_8);
                                } catch (IOException e) {
                                    throw new LlmException(
                                            "batch: could not read "
                                                    + fileId.get()
                                                    + ": "
                                                    + e.getMessage());
                                }
                                for (String line : content.split("\n")) {
                                    if (line.isBlank()) continue;
                                    JsonNode item;
                                    try {
                                        item = Recipe.JSON.readTree(line);
                                    } catch (JsonProcessingException e) {
                                        throw new LlmException("batch: invalid output line");
                                    }
                                    String id = item.path("custom_id").asText();
                                    JsonNode body = item.path("response").path("body");
                                    if (!item.path("error").isNull()
                                                    && !item.path("error").isMissingNode()
                                            || item.path("response").path("status_code").asInt()
                                                    != 200
                                            || body.isMissingNode()) {
                                        results.put(id, new BatchItem(id, null, "errored"));
                                        continue;
                                    }
                                    JsonNode u = body.path("usage");
                                    totals[0] += u.path("input_tokens").asLong();
                                    totals[1] += u.path("output_tokens").asLong();
                                    totals[2] +=
                                            u.path("input_tokens_details")
                                                    .path("cached_tokens")
                                                    .asLong();
                                    StringBuilder text = new StringBuilder();
                                    for (JsonNode o : body.path("output"))
                                        if ("message".equals(o.path("type").asText()))
                                            for (JsonNode c : o.path("content"))
                                                if ("output_text".equals(c.path("type").asText()))
                                                    text.append(c.path("text").asText());
                                    results.put(id, LlmClient.parseBatchItem(id, text.toString()));
                                }
                            }
                            usage.set(totals[0], totals[1], totals[2], null);
                            return results;
                        });
        String fallback = status[0].equals("completed") ? "missing" : status[0];
        List<BatchItem> out = new ArrayList<>();
        for (int i = 0; i < requests.size(); i++) {
            BatchItem item = found.get("r" + i);
            String id = requests.get(i).id();
            out.add(
                    item == null
                            ? new BatchItem(id, null, fallback)
                            : new BatchItem(id, item.value(), item.error()));
        }
        return out;
    }

    @Override
    public void streamText(String system, List<Chat.Message> messages, Consumer<String> onDelta) {
        LOG.info(() -> "openai " + model + " -> stream (" + messages.size() + " messages)");
        ResponseCreateParams params =
                ResponseCreateParams.builder()
                        .model(model)
                        .instructions(system)
                        .inputOfResponse(toOpenAI(messages))
                        .build();
        Telemetry.observe(
                "openai",
                model,
                "chat",
                null,
                usage -> {
                    try (StreamResponse<ResponseStreamEvent> stream =
                            client.responses().createStreaming(params)) {
                        stream.stream()
                                .forEach(
                                        event -> {
                                            event.outputTextDelta()
                                                    .ifPresent(
                                                            delta -> onDelta.accept(delta.delta()));
                                            event.completed()
                                                    .flatMap(done -> done.response().usage())
                                                    .ifPresent(u -> setUsage(usage, u));
                                        });
                    }
                    return null;
                });
    }

    private static List<ResponseInputItem> toOpenAI(List<Chat.Message> messages) {
        List<ResponseInputItem> items = new ArrayList<>();
        for (Chat.Message message : messages) {
            String content = message.content() == null ? "" : message.content();
            if (message.role().equals("tool")) {
                items.add(
                        ResponseInputItem.ofFunctionCallOutput(
                                ResponseInputItem.FunctionCallOutput.builder()
                                        .callId(message.toolCallId())
                                        .output(content)
                                        .build()));
            } else if (message.hasToolCalls()) {
                if (!content.isEmpty()) items.add(text(EasyInputMessage.Role.ASSISTANT, content));
                for (Chat.ToolCall call : message.toolCalls()) {
                    items.add(
                            ResponseInputItem.ofFunctionCall(
                                    ResponseFunctionToolCall.builder()
                                            .callId(call.id())
                                            .name(call.name())
                                            .arguments(call.arguments().toString())
                                            .build()));
                }
            } else {
                items.add(
                        text(
                                message.role().equals("assistant")
                                        ? EasyInputMessage.Role.ASSISTANT
                                        : EasyInputMessage.Role.USER,
                                content));
            }
        }
        return items;
    }

    private static ResponseInputItem text(EasyInputMessage.Role role, String content) {
        return ResponseInputItem.ofEasyInputMessage(
                EasyInputMessage.builder().role(role).content(content).build());
    }

    @Override
    public List<double[]> embed(List<String> texts) {
        String embeddingModel = LlmClient.embeddingModel(DEFAULT_OPENAI_EMBEDDING_MODEL);
        LOG.info(() -> "openai " + embeddingModel + " -> embed (" + texts.size() + " texts)");
        CreateEmbeddingResponse response =
                Telemetry.observe(
                        "openai",
                        embeddingModel,
                        "embeddings",
                        null,
                        usage -> {
                            CreateEmbeddingResponse r =
                                    client.embeddings()
                                            .create(
                                                    EmbeddingCreateParams.builder()
                                                            .model(embeddingModel)
                                                            .inputOfArrayOfStrings(texts)
                                                            .build());
                            usage.set(r.usage().promptTokens(), 0L);
                            return r;
                        });
        return response.data().stream()
                .sorted(java.util.Comparator.comparingLong(Embedding::index))
                .map(e -> e.embedding().stream().mapToDouble(Float::doubleValue).toArray())
                .toList();
    }
}
