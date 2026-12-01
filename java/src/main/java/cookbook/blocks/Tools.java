package cookbook.blocks;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Building block 03 · Tools: the model asks, code executes, in a bounded loop. Spec:
 * recipes/building-blocks/03-tools
 */
public final class Tools {
    private static final Logger LOG = Logger.getLogger(Tools.class.getName());
    private static final Recipe RECIPE = new Recipe("building-blocks/03-tools");

    private Tools() {}

    public record Input(String question) {}

    public record ExecutedTool(String name, JsonNode arguments, JsonNode result) {}

    public record Result(String status, String answer, int steps, List<ExecutedTool> toolCalls) {}

    record Config(int maxSteps) {}

    /** A read-only lookup in local data: deterministic, testable, no network. */
    public static JsonNode getOrderStatus(String orderId) {
        for (JsonNode order : RECIPE.readAsset("data/orders.json")) {
            if (order.path("order_id").asText().equals(orderId)) return order;
        }
        return Recipe.JSON.valueToTree(Map.of("error", "order not found: " + orderId));
    }

    // Errors are returned as tool results, so the model can react to them
    private static JsonNode execute(String name, JsonNode arguments) {
        return switch (name) {
            case "get_order_status" -> getOrderStatus(arguments.path("order_id").asText());
            default -> Recipe.JSON.valueToTree(Map.of("error", "unknown tool: " + name));
        };
    }

    public static Result run(LlmClient llm, Input input) {
        String system = RECIPE.prompt("system");
        List<Chat.ToolDefinition> tools =
                Recipe.JSON.convertValue(
                        RECIPE.readAsset("tools.json"),
                        new TypeReference<List<Chat.ToolDefinition>>() {});
        int maxSteps = RECIPE.config(Config.class).maxSteps();
        List<Chat.Message> messages = new ArrayList<>(List.of(Chat.Message.user(input.question())));
        List<ExecutedTool> executed = new ArrayList<>();

        for (int step = 1; step <= maxSteps; step++) {
            Chat.Turn turn = llm.chat(system, messages, tools);
            if (turn.toolCalls().isEmpty())
                return new Result("answered", turn.text(), step, List.copyOf(executed));

            messages.add(Chat.Message.assistantToolCalls(turn.text(), turn.toolCalls()));
            for (Chat.ToolCall call : turn.toolCalls()) {
                JsonNode result = execute(call.name(), call.arguments());
                LOG.info(() -> "tool " + call.name() + "(" + call.arguments() + ") -> " + result);
                executed.add(new ExecutedTool(call.name(), call.arguments(), result));
                messages.add(Chat.Message.toolResult(call.id(), result.toString()));
            }
        }

        LOG.warning("max steps reached");
        return new Result("max_steps_reached", null, maxSteps, List.copyOf(executed));
    }
}
