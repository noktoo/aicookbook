package cookbook.agents;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.ArrayList;
import java.util.List;

/**
 * Agent harness: one agent with a runtime (knowledge base + billing API), policy hooks, budgets and
 * a validated structured report. Spec: recipes/agents/harness
 */
public final class Harness {
    private static final Recipe RECIPE = new Recipe("agents/harness");

    private Harness() {}

    public record Input(String task) {}

    public record Config(
            String knowledgeDir,
            List<String> fileTools,
            int maxSteps,
            int maxToolCalls,
            int maxToolResultChars,
            int autoRefundLimit)
            implements AgentRuntime.Config {}

    public record Result(
            String status,
            JsonNode report,
            int steps,
            List<AgentRuntime.IssuedRefund> refunds,
            List<AgentRuntime.PendingApproval> pendingApprovals,
            List<AgentRuntime.LoggedCall> toolCalls) {}

    public static Result run(LlmClient llm, Input input) {
        Config config = RECIPE.config(Config.class);
        AgentRuntime runtime = new AgentRuntime(config, RECIPE.root());
        List<String> names = new ArrayList<>(config.fileTools());
        names.addAll(List.of("check_payment_gateway", "issue_refund"));
        List<Chat.ToolDefinition> tools = new ArrayList<>(runtime.tools(names));
        tools.addAll(
                Recipe.JSON.convertValue(
                        RECIPE.readAsset("tools.json"),
                        new TypeReference<List<Chat.ToolDefinition>>() {}));
        AgentRuntime.LoopOutcome outcome =
                AgentRuntime.runLoop(
                        llm,
                        RECIPE.prompt("system"),
                        input.task(),
                        tools,
                        runtime::execute,
                        config.maxSteps(),
                        "submit_report",
                        runtime::checkRefundId,
                        RECIPE.prompt("reminder"));
        return new Result(
                outcome.status(),
                outcome.finalValue(),
                outcome.steps(),
                List.copyOf(runtime.billing.refunds),
                List.copyOf(runtime.billing.pending),
                outcome.toolCalls());
    }
}
