package cookbook.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.logging.Logger;

/**
 * MCP agent: discover tools from an MCP server and bridge them into the chat tool loop. Spec:
 * recipes/mcp/agent
 */
public final class Agent {
    private static final Logger LOG = Logger.getLogger(Agent.class.getName());
    private static final Recipe RECIPE = new Recipe("mcp/agent");

    private Agent() {}

    public record Input(String question) {}

    public record ExecutedTool(String name, JsonNode arguments, JsonNode result) {}

    public record Result(
            String status,
            String answer,
            int steps,
            List<String> tools,
            List<ExecutedTool> toolCalls) {}

    record Config(int maxSteps) {}

    /** SDK-generated schemas differ; normalise to what both providers' strict modes accept. */
    public static JsonNode strictSchema(JsonNode schema) {
        ObjectNode properties = Recipe.JSON.createObjectNode();
        schema.path("properties")
                .properties()
                .forEach(
                        field -> {
                            ObjectNode definition = field.getValue().deepCopy();
                            definition.remove("title");
                            properties.set(field.getKey(), definition);
                        });
        ObjectNode result = Recipe.JSON.createObjectNode().put("type", "object");
        result.set("properties", properties);
        result.set(
                "required",
                Recipe.JSON.valueToTree(
                        properties.properties().stream().map(Map.Entry::getKey).toList()));
        result.put("additionalProperties", false);
        return result;
    }

    /**
     * MCP_SERVER_COMMAND (any language, over stdio), otherwise the Java support server as a
     * subprocess on the current classpath. The Java SDK only offers process-based stdio, so there
     * is no in-process option here.
     */
    static ServerParameters serverParameters() {
        String command = System.getenv("MCP_SERVER_COMMAND");
        if (command != null && !command.isBlank()) {
            String[] parts = command.trim().split("\\s+");
            return ServerParameters.builder(parts[0])
                    .args(Arrays.copyOfRange(parts, 1, parts.length))
                    .build();
        }
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return ServerParameters.builder(java)
                .args("-cp", System.getProperty("java.class.path"), SupportServer.class.getName())
                .build();
    }

    public static McpSyncClient connect() {
        McpSyncClient client =
                McpClient.sync(
                                new StdioClientTransport(
                                        serverParameters(), McpJsonDefaults.getMapper()))
                        .requestTimeout(Duration.ofSeconds(30))
                        .build();
        client.initialize();
        return client;
    }

    static JsonNode parse(McpSchema.CallToolResult result) {
        String text =
                result.content().stream()
                        .filter(McpSchema.TextContent.class::isInstance)
                        .map(content -> ((McpSchema.TextContent) content).text())
                        .findFirst()
                        .orElse("");
        if (Boolean.TRUE.equals(result.isError()))
            return Recipe.JSON.valueToTree(Map.of("error", text));
        try {
            JsonNode parsed = Recipe.JSON.readTree(text);
            return parsed.isObject() ? parsed : Recipe.JSON.valueToTree(Map.of("result", parsed));
        } catch (JsonProcessingException e) {
            return Recipe.JSON.valueToTree(Map.of("text", text));
        }
    }

    @SuppressWarnings("unchecked")
    public static Result run(LlmClient llm, Input input) {
        McpSyncClient client = connect();
        try {
            List<Chat.ToolDefinition> tools = new ArrayList<>();
            for (McpSchema.Tool tool : client.listTools().tools()) {
                tools.add(
                        new Chat.ToolDefinition(
                                tool.name(),
                                tool.description() == null ? "" : tool.description(),
                                strictSchema(Recipe.JSON.valueToTree(tool.inputSchema()))));
            }
            Set<String> known =
                    new TreeSet<>(tools.stream().map(Chat.ToolDefinition::name).toList());
            List<String> toolNames = List.copyOf(known);
            String system = RECIPE.prompt("system");
            int maxSteps = RECIPE.config(Config.class).maxSteps();
            List<Chat.Message> messages =
                    new ArrayList<>(List.of(Chat.Message.user(input.question())));
            List<ExecutedTool> executed = new ArrayList<>();

            for (int step = 1; step <= maxSteps; step++) {
                Chat.Turn turn = llm.chat(system, messages, tools);
                if (turn.toolCalls().isEmpty()) {
                    return new Result(
                            "answered", turn.text(), step, toolNames, List.copyOf(executed));
                }
                messages.add(Chat.Message.assistantToolCalls(turn.text(), turn.toolCalls()));
                for (Chat.ToolCall call : turn.toolCalls()) {
                    JsonNode result =
                            known.contains(call.name())
                                    ? parse(
                                            client.callTool(
                                                    new McpSchema.CallToolRequest(
                                                            call.name(),
                                                            Recipe.JSON.convertValue(
                                                                    call.arguments(), Map.class))))
                                    : Recipe.JSON.valueToTree(
                                            Map.of("error", "unknown tool: " + call.name()));
                    LOG.info(
                            () -> "mcp " + call.name() + "(" + call.arguments() + ") -> " + result);
                    executed.add(new ExecutedTool(call.name(), call.arguments(), result));
                    messages.add(Chat.Message.toolResult(call.id(), result.toString()));
                }
            }
            return new Result(
                    "max_steps_reached", null, maxSteps, toolNames, List.copyOf(executed));
        } finally {
            client.closeGracefully(); // lifecycle: always close the session and the server process
        }
    }
}
