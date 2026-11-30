package cookbook;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonValue;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseFormatTextJsonSchemaConfig;
import com.openai.models.responses.ResponseTextConfig;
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

        ResponseFormatTextJsonSchemaConfig.Schema.Builder schemaBuilder = ResponseFormatTextJsonSchemaConfig.Schema.builder();
        schema.properties().forEach(field ->
                schemaBuilder.putAdditionalProperty(field.getKey(), JsonValue.from(Recipe.JSON.convertValue(field.getValue(), Object.class))));

        Response response = client.responses().create(ResponseCreateParams.builder()
                .model(model)
                .instructions(system)
                .input(user)
                .text(ResponseTextConfig.builder()
                        .format(ResponseFormatTextJsonSchemaConfig.builder()
                                .name(schemaName)
                                .schema(schemaBuilder.build())
                                .strict(true)
                                .build())
                        .build())
                .build());

        // The Java SDK has no output_text helper: collect the text parts of all output messages
        String text = response.output().stream()
                .flatMap(item -> item.message().stream())
                .flatMap(message -> message.content().stream())
                .flatMap(content -> content.outputText().stream())
                .map(outputText -> outputText.text())
                .collect(Collectors.joining());
        if (text.isEmpty()) throw new LlmException(schemaName + ": empty output (status=" + response.status() + ")");
        try {
            return Recipe.JSON.readTree(text);
        } catch (JsonProcessingException e) {
            throw new LlmException(schemaName + ": invalid JSON: " + e.getOriginalMessage());
        }
    }
}
