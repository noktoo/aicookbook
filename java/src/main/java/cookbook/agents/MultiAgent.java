package cookbook.agents;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Multi-agent orchestration: an orchestrator delegates to specialist subagents, each with its own
 * prompt, tools and context; only their final answers come back. Spec: recipes/agents/multi-agent
 */
public final class MultiAgent {
    private static final Logger LOG = Logger.getLogger(MultiAgent.class.getName());
    private static final Recipe RECIPE = new Recipe("agents/multi-agent");

    private MultiAgent() {}

    public record AgentSpec(String description, List<String> tools) {}

    public record Config(
            String knowledgeDir,
            int maxSteps,
            int subagentMaxSteps,
            int maxToolCalls,
            int maxToolResultChars,
            int autoRefundLimit,
            List<String> orchestratorTools,
            Map<String, AgentSpec> agents)
            implements AgentRuntime.Config {}

    public record Delegation(
            String agent,
            String task,
            String status,
            JsonNode answer,
            int steps,
            List<AgentRuntime.LoggedCall> toolCalls) {}

    public record Result(
            String status,
            JsonNode report,
            int steps,
            List<Delegation> delegations,
            List<AgentRuntime.IssuedRefund> refunds,
            List<AgentRuntime.PendingApproval> pendingApprovals,
            List<AgentRuntime.LoggedCall> toolCalls) {}

    public static Result run(LlmClient llm, Harness.Input input) {
        Config config = RECIPE.config(Config.class);
        AgentRuntime runtime = new AgentRuntime(config, RECIPE.root());
        Map<String, Chat.ToolDefinition> own = new LinkedHashMap<>();
        Recipe.JSON
                .convertValue(
                        RECIPE.readAsset("tools.json"),
                        new TypeReference<List<Chat.ToolDefinition>>() {})
                .forEach(d -> own.put(d.name(), d));
        List<Chat.ToolDefinition> tools =
                config.orchestratorTools().stream()
                        .map(n -> own.containsKey(n) ? own.get(n) : runtime.definitions.get(n))
                        .toList();
        List<Delegation> delegations = new ArrayList<>();

        AgentRuntime.Execute execute =
                (name, args) -> {
                    if (!name.equals("delegate")) return runtime.execute(name, args);
                    String agentName = args.path("agent").asText();
                    AgentSpec agent = config.agents().get(agentName);
                    if (agent == null) {
                        return new AgentRuntime.Outcome(
                                Recipe.JSON
                                        .createObjectNode()
                                        .put("error", "unknown agent: " + agentName),
                                "blocked");
                    }
                    String task = args.path("task").asText();
                    // Context isolation: the subagent sees only its task, never the orchestrator's
                    // conversation
                    AgentRuntime.LoopOutcome outcome =
                            AgentRuntime.runLoop(
                                    llm,
                                    RECIPE.prompt(agentName),
                                    task,
                                    runtime.tools(agent.tools()),
                                    runtime::execute,
                                    config.subagentMaxSteps(),
                                    null,
                                    null,
                                    null);
                    delegations.add(
                            new Delegation(
                                    agentName,
                                    task,
                                    outcome.status(),
                                    outcome.finalValue(),
                                    outcome.steps(),
                                    outcome.toolCalls()));
                    LOG.info(() -> "delegate " + agentName + " -> " + outcome.status());
                    ObjectNode result =
                            Recipe.JSON
                                    .createObjectNode()
                                    .put("agent", agentName)
                                    .put("status", outcome.status());
                    result.set("answer", outcome.finalValue());
                    return new AgentRuntime.Outcome(result, "executed");
                };

        AgentRuntime.LoopOutcome outcome =
                AgentRuntime.runLoop(
                        llm,
                        RECIPE.prompt("orchestrator"),
                        input.task(),
                        tools,
                        execute,
                        config.maxSteps(),
                        "submit_report",
                        runtime::checkRefundId,
                        RECIPE.prompt("reminder"));
        return new Result(
                outcome.status(),
                outcome.finalValue(),
                outcome.steps(),
                List.copyOf(delegations),
                List.copyOf(runtime.billing.refunds),
                List.copyOf(runtime.billing.pending),
                outcome.toolCalls());
    }
}
