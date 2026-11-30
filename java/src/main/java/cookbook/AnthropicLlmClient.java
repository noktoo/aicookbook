package cookbook;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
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
        schema.properties().forEach(field ->
                schemaBuilder.putAdditionalProperty(field.getKey(), JsonValue.from(Recipe.JSON.convertValue(field.getValue(), Object.class))));

        Message message = client.messages().create(MessageCreateParams.builder()
                .model(model)
                .maxTokens(maxTokens)
                .system(system)
                .addUserMessage(user)
                .outputConfig(OutputConfig.builder()
                        .format(JsonOutputFormat.builder().schema(schemaBuilder.build()).build())
                        .build())
                .build());

        message.stopReason()
                .filter(reason -> reason.equals(StopReason.MAX_TOKENS) || reason.equals(StopReason.REFUSAL))
                .ifPresent(reason -> {
                    throw new LlmException(schemaName + ": stop_reason=" + reason);
                });

        String text = message.content().stream()
                .flatMap(block -> block.text().stream())
                .map(textBlock -> textBlock.text())
                .findFirst()
                .orElseThrow(() -> new LlmException(schemaName + ": no text block in response"));
        try {
            return Recipe.JSON.readTree(text);
        } catch (JsonProcessingException e) {
            throw new LlmException(schemaName + ": invalid JSON: " + e.getOriginalMessage());
        }
    }
}
