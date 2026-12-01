package cookbook;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.anthropic.models.messages.Usage;
import com.anthropic.models.messages.batches.BatchCreateParams;
import com.anthropic.models.messages.batches.MessageBatch;
import com.anthropic.models.messages.batches.MessageBatchIndividualResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Logger;

/** Claude via the Messages API with native structured outputs (outputConfig.format). */
public final class AnthropicLlmClient implements LlmClient {

    private static final Logger LOG = Logger.getLogger(AnthropicLlmClient.class.getName());

    private final AnthropicClient client;
    private final String model;
    private final long maxTokens;

    public AnthropicLlmClient(String model) {
        this(model, AnthropicOkHttpClient.fromEnv(), 8192); // reads ANTHROPIC_API_KEY
    }

    public AnthropicLlmClient(String model, AnthropicClient client, long maxTokens) {
        this.model = model;
        this.client = client;
        this.maxTokens = maxTokens;
    }

    @Override
    public JsonNode completeJson(String system, String user, String schemaName, JsonNode schema) {
        LOG.info(() -> "anthropic " + model + " -> " + schemaName);

        JsonOutputFormat.Schema.Builder schemaBuilder = JsonOutputFormat.Schema.builder();
        schema.properties()
                .forEach(
                        field ->
                                schemaBuilder.putAdditionalProperty(
                                        field.getKey(),
                                        JsonValue.from(
                                                Recipe.JSON.convertValue(
                                                        field.getValue(), Object.class))));

        Message message =
                Telemetry.observe(
                        "anthropic",
                        model,
                        "chat",
                        schemaName,
                        usage -> {
                            Message m =
                                    client.messages()
                                            .create(
                                                    MessageCreateParams.builder()
                                                            .model(model)
                                                            .maxTokens(maxTokens)
                                                            .system(system)
                                                            .cacheControl(cache())
                                                            .addUserMessage(user)
                                                            .outputConfig(
                                                                    OutputConfig.builder()
                                                                            .format(
                                                                                    JsonOutputFormat
                                                                                            .builder()
                                                                                            .schema(
                                                                                                    schemaBuilder
                                                                                                            .build())
                                                                                            .build())
                                                                            .build())
                                                            .build());
                            setUsage(usage, m.usage());
                            return m;
                        });

        message.stopReason()
                .filter(
                        reason ->
                                reason.equals(StopReason.MAX_TOKENS)
                                        || reason.equals(StopReason.REFUSAL))
                .ifPresent(
                        reason -> {
                            throw new LlmException(
                                    schemaName + ": stop_reason=" + reason,
                                    reason.asString(),
                                    false);
                        });

        String text =
                message.content().stream()
                        .flatMap(block -> block.text().stream())
                        .map(textBlock -> textBlock.text())
                        .findFirst()
                        .orElseThrow(
                                () -> new LlmException(schemaName + ": no text block in response"));
        try {
            return Recipe.JSON.readTree(text);
        } catch (JsonProcessingException e) {
            throw new LlmException(schemaName + ": invalid JSON: " + e.getOriginalMessage());
        }
    }

    @Override
    public Chat.Turn chat(
            String system, List<Chat.Message> messages, List<Chat.ToolDefinition> tools) {
        LOG.info(() -> "anthropic " + model + " -> chat (" + messages.size() + " messages)");
        MessageCreateParams.Builder params =
                MessageCreateParams.builder()
                        .model(model)
                        .maxTokens(maxTokens)
                        .system(system)
                        .cacheControl(cache());
        toAnthropic(messages).forEach(params::addMessage);
        for (Chat.ToolDefinition tool : tools == null ? List.<Chat.ToolDefinition>of() : tools) {
            Tool.InputSchema.Builder schema = Tool.InputSchema.builder();
            tool.inputSchema()
                    .properties()
                    .forEach(
                            field -> {
                                if (!field.getKey().equals("type"))
                                    schema.putAdditionalProperty(
                                            field.getKey(), toJsonValue(field.getValue()));
                            });
            params.addTool(
                    Tool.builder()
                            .name(tool.name())
                            .description(tool.description())
                            .inputSchema(schema.build())
                            .build());
        }

        Message message =
                Telemetry.observe(
                        "anthropic",
                        model,
                        "chat",
                        null,
                        usage -> {
                            Message m = client.messages().create(params.build());
                            setUsage(usage, m.usage());
                            return m;
                        });
        message.stopReason()
                .filter(
                        reason ->
                                reason.equals(StopReason.MAX_TOKENS)
                                        || reason.equals(StopReason.REFUSAL))
                .ifPresent(
                        reason -> {
                            throw new LlmException(
                                    "chat: stop_reason=" + reason, reason.asString(), false);
                        });

        StringBuilder text = new StringBuilder();
        List<Chat.ToolCall> calls = new ArrayList<>();
        for (ContentBlock block : message.content()) {
            block.text().ifPresent(t -> text.append(t.text()));
            block.toolUse()
                    .ifPresent(
                            use ->
                                    calls.add(
                                            new Chat.ToolCall(
                                                    use.id(),
                                                    use.name(),
                                                    Recipe.JSON.valueToTree(use._input()))));
        }
        return new Chat.Turn(text.isEmpty() ? null : text.toString(), calls);
    }

    /**
     * Message Batches API: one batch, polled until it has ended, results matched by custom_id (r0,
     * r1, ...).
     */
    @Override
    public List<BatchItem> completeJsonBatch(List<BatchRequest> requests) {
        String schemaName = requests.isEmpty() ? "" : requests.get(0).schemaName();
        LOG.info(
                () ->
                        "anthropic "
                                + model
                                + " -> batch of "
                                + requests.size()
                                + " ("
                                + schemaName
                                + ")");
        BatchCreateParams.Builder create = BatchCreateParams.builder();
        for (int i = 0; i < requests.size(); i++) {
            BatchRequest r = requests.get(i);
            JsonOutputFormat.Schema.Builder schema = JsonOutputFormat.Schema.builder();
            r.schema()
                    .properties()
                    .forEach(
                            field ->
                                    schema.putAdditionalProperty(
                                            field.getKey(), toJsonValue(field.getValue())));
            create.addRequest(
                    BatchCreateParams.Request.builder()
                            .customId("r" + i)
                            .params(
                                    BatchCreateParams.Request.Params.builder()
                                            .model(model)
                                            .maxTokens(maxTokens)
                                            .system(r.system())
                                            .addUserMessage(r.user())
                                            .outputConfig(
                                                    OutputConfig.builder()
                                                            .format(
                                                                    JsonOutputFormat.builder()
                                                                            .schema(schema.build())
                                                                            .build())
                                                            .build())
                                            .cacheControl(cache())
                                            .build())
                            .build());
        }
        Map<String, BatchItem> found =
                Telemetry.observe(
                        "anthropic",
                        model,
                        "chat",
                        "batch:" + schemaName,
                        usage -> {
                            MessageBatch batch = client.messages().batches().create(create.build());
                            long deadline = System.nanoTime() + LlmClient.batchTimeout().toNanos();
                            while (!batch.processingStatus()
                                    .equals(MessageBatch.ProcessingStatus.ENDED)) {
                                if (System.nanoTime() > deadline)
                                    throw new LlmException(
                                            "batch " + batch.id() + " did not end in time",
                                            "timeout",
                                            false);
                                sleep(LlmClient.batchPoll());
                                batch = client.messages().batches().retrieve(batch.id());
                            }
                            Map<String, BatchItem> results = new HashMap<>();
                            long[] totals = new long[4];
                            try (StreamResponse<MessageBatchIndividualResponse> stream =
                                    client.messages().batches().resultsStreaming(batch.id())) {
                                stream.stream()
                                        .forEach(
                                                item -> {
                                                    var ok = item.result().succeeded();
                                                    if (ok.isEmpty()) {
                                                        String error =
                                                                item.result().isErrored()
                                                                        ? "errored"
                                                                        : item.result().isExpired()
                                                                                ? "expired"
                                                                                : "canceled";
                                                        results.put(
                                                                item.customId(),
                                                                new BatchItem(
                                                                        item.customId(),
                                                                        null,
                                                                        error));
                                                        return;
                                                    }
                                                    Message m = ok.get().message();
                                                    long read =
                                                            m.usage()
                                                                    .cacheReadInputTokens()
                                                                    .orElse(0L);
                                                    long write =
                                                            m.usage()
                                                                    .cacheCreationInputTokens()
                                                                    .orElse(0L);
                                                    totals[0] +=
                                                            m.usage().inputTokens() + read + write;
                                                    totals[1] += m.usage().outputTokens();
                                                    totals[2] += read;
                                                    totals[3] += write;
                                                    String text =
                                                            m.content().stream()
                                                                    .flatMap(b -> b.text().stream())
                                                                    .map(t -> t.text())
                                                                    .findFirst()
                                                                    .orElse(null);
                                                    results.put(
                                                            item.customId(),
                                                            LlmClient.parseBatchItem(
                                                                    item.customId(), text));
                                                });
                            }
                            usage.set(totals[0], totals[1], totals[2], totals[3]);
                            return results;
                        });
        List<BatchItem> out = new ArrayList<>();
        for (int i = 0; i < requests.size(); i++) {
            BatchItem item = found.get("r" + i);
            String id = requests.get(i).id();
            out.add(
                    item == null
                            ? new BatchItem(id, null, "missing")
                            : new BatchItem(id, item.value(), item.error()));
        }
        return out;
    }

    private static void sleep(java.time.Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("batch polling interrupted");
        }
    }

    @Override
    public void streamText(String system, List<Chat.Message> messages, Consumer<String> onDelta) {
        LOG.info(() -> "anthropic " + model + " -> stream (" + messages.size() + " messages)");
        MessageCreateParams.Builder params =
                MessageCreateParams.builder()
                        .model(model)
                        .maxTokens(maxTokens)
                        .system(system)
                        .cacheControl(cache());
        toAnthropic(messages).forEach(params::addMessage);
        Telemetry.observe(
                "anthropic",
                model,
                "chat",
                null,
                usage -> {
                    Usage[] first = {null};
                    try (StreamResponse<RawMessageStreamEvent> stream =
                            client.messages().createStreaming(params.build())) {
                        stream.stream()
                                .forEach(
                                        event -> {
                                            event.messageStart()
                                                    .ifPresent(
                                                            start ->
                                                                    first[0] =
                                                                            start.message()
                                                                                    .usage());
                                            event.contentBlockDelta()
                                                    .flatMap(block -> block.delta().text())
                                                    .ifPresent(text -> onDelta.accept(text.text()));
                                            event.messageDelta()
                                                    .ifPresent(
                                                            delta -> {
                                                                if (first[0] != null)
                                                                    setUsage(
                                                                            usage,
                                                                            first[0],
                                                                            delta.usage()
                                                                                    .outputTokens());
                                                            });
                                        });
                    }
                    return null;
                });
    }

    /**
     * Automatic caching: one top-level marker, the API caches up to the last cacheable block and
     * moves it forward as the conversation grows. Prompts below the model's minimum (e.g. 512
     * tokens) are simply not cached.
     */
    private static CacheControlEphemeral cache() {
        return LlmClient.promptCacheEnabled() ? CacheControlEphemeral.builder().build() : null;
    }

    private static void setUsage(Telemetry.Usage usage, Usage u) {
        setUsage(usage, u, u.outputTokens());
    }

    /**
     * Anthropic's input_tokens excludes cache reads and writes; the neutral total includes them.
     */
    private static void setUsage(Telemetry.Usage usage, Usage u, long outputTokens) {
        long read = u.cacheReadInputTokens().orElse(0L);
        long write = u.cacheCreationInputTokens().orElse(0L);
        usage.set(u.inputTokens() + read + write, outputTokens, read, write);
    }

    /**
     * Neutral messages -> Anthropic: tool calls become tool_use blocks, consecutive tool results
     * share one user turn.
     */
    private static List<MessageParam> toAnthropic(List<Chat.Message> messages) {
        List<MessageParam> result = new ArrayList<>();
        List<ContentBlockParam> toolResults = new ArrayList<>();
        for (Chat.Message message : messages) {
            if (message.role().equals("tool")) {
                toolResults.add(
                        ContentBlockParam.ofToolResult(
                                ToolResultBlockParam.builder()
                                        .toolUseId(message.toolCallId())
                                        .content(message.content() == null ? "" : message.content())
                                        .build()));
                continue;
            }
            if (!toolResults.isEmpty()) {
                result.add(MessageParam.ofUserOfContentBlockParams(List.copyOf(toolResults)));
                toolResults.clear();
            }
            if (message.hasToolCalls()) {
                List<ContentBlockParam> blocks = new ArrayList<>();
                if (message.content() != null && !message.content().isEmpty())
                    blocks.add(ContentBlockParam.ofText(message.content()));
                for (Chat.ToolCall call : message.toolCalls()) {
                    ToolUseBlockParam.Input.Builder input = ToolUseBlockParam.Input.builder();
                    toJsonValueMap(call.arguments()).forEach(input::putAdditionalProperty);
                    blocks.add(
                            ContentBlockParam.ofToolUse(
                                    ToolUseBlockParam.builder()
                                            .id(call.id())
                                            .name(call.name())
                                            .input(input.build())
                                            .build()));
                }
                result.add(MessageParam.ofAssistantOfContentBlockParams(blocks));
            } else if (message.role().equals("assistant")) {
                result.add(
                        MessageParam.ofAssistant(
                                message.content() == null ? "" : message.content()));
            } else {
                result.add(MessageParam.ofUser(message.content() == null ? "" : message.content()));
            }
        }
        if (!toolResults.isEmpty())
            result.add(MessageParam.ofUserOfContentBlockParams(List.copyOf(toolResults)));
        return result;
    }

    private static JsonValue toJsonValue(JsonNode node) {
        return JsonValue.from(Recipe.JSON.convertValue(node, Object.class));
    }

    private static Map<String, JsonValue> toJsonValueMap(JsonNode node) {
        Map<String, JsonValue> map = new LinkedHashMap<>();
        node.properties().forEach(field -> map.put(field.getKey(), toJsonValue(field.getValue())));
        return map;
    }

    /** Anthropic has no embeddings API; the factory pairs it with another embedder. */
    @Override
    public List<double[]> embed(List<String> texts) {
        throw new LlmException(
                "Anthropic has no embeddings API: set EMBEDDING_PROVIDER=openai, ollama or hash",
                "embeddings_unsupported",
                false);
    }
}
