package cookbook;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonValue;
import com.openai.core.http.StreamResponse;
import com.openai.models.embeddings.CreateEmbeddingResponse;
import com.openai.models.embeddings.Embedding;
import com.openai.models.embeddings.EmbeddingCreateParams;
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

import java.util.ArrayList;
import java.util.List;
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
                            usage.set(
                                    r.usage().map(u -> u.inputTokens()).orElse(null),
                                    r.usage().map(u -> u.outputTokens()).orElse(null));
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
                            usage.set(
                                    r.usage().map(u -> u.inputTokens()).orElse(null),
                                    r.usage().map(u -> u.outputTokens()).orElse(null));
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

    /** Neutral messages -> Responses API items (function_call / function_call_output). */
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
                                                    .ifPresent(
                                                            u ->
                                                                    usage.set(
                                                                            u.inputTokens(),
                                                                            u.outputTokens()));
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
