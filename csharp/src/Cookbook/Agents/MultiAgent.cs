// Multi-agent orchestration: an orchestrator delegates to specialist subagents, each with its own prompt,
// tools and context; only their final answers come back. Spec: recipes/agents/multi-agent
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Cookbook.Agents;

public sealed record AgentSpec(string Description, List<string> Tools);
public sealed record MultiAgentConfig(
    string KnowledgeDir, int MaxSteps, int SubagentMaxSteps, int MaxToolCalls, int MaxToolResultChars, int AutoRefundLimit,
    List<string> OrchestratorTools, Dictionary<string, AgentSpec> Agents) : IRuntimeConfig;
public sealed record Delegation(string Agent, string Task, string Status, JsonElement? Answer, int Steps, List<LoggedCall> ToolCalls);
public sealed record MultiAgentResult(
    string Status, JsonElement? Report, int Steps, List<Delegation> Delegations, List<IssuedRefund> Refunds,
    List<PendingApproval> PendingApprovals, List<LoggedCall> ToolCalls);

public static class MultiAgent
{
    private static readonly Recipe Recipe = new("agents/multi-agent");

    public static async Task<MultiAgentResult> RunAsync(ILlmClient llm, AgentTaskInput input, CancellationToken ct = default)
    {
        var config = Recipe.Config<MultiAgentConfig>();
        var runtime = new Runtime(config, Recipe.Root);
        var own = Recipe.ReadAsset<List<ToolDefinition>>("tools.json").ToDictionary(d => d.Name);
        var tools = config.OrchestratorTools.Select(n => own.TryGetValue(n, out var d) ? d : runtime.Definitions[n]).ToList();
        var delegations = new List<Delegation>();

        async Task<(JsonObject, string)> Execute(string name, JsonElement args)
        {
            if (name != "delegate") return runtime.Execute(name, args);
            var agentName = args.TryGetProperty("agent", out var a) && a.ValueKind == JsonValueKind.String ? a.GetString()! : "";
            if (!config.Agents.TryGetValue(agentName, out var agent))
                return (new JsonObject { ["error"] = $"unknown agent: {agentName}" }, "blocked");
            var task = args.TryGetProperty("task", out var t) && t.ValueKind == JsonValueKind.String ? t.GetString()! : "";
            // Context isolation: the subagent sees only its task, never the orchestrator's conversation
            var outcome = await Runtime.RunLoopAsync(
                llm, Recipe.Prompt(agentName), task, runtime.Tools(agent.Tools), runtime.ExecuteAsync, config.SubagentMaxSteps, ct: ct);
            delegations.Add(new Delegation(agentName, task, outcome.Status, outcome.Final, outcome.Steps, outcome.ToolCalls));
            Console.Error.WriteLine($"delegate {agentName} -> {outcome.Status}");
            return (new JsonObject
            {
                ["agent"] = agentName,
                ["status"] = outcome.Status,
                ["answer"] = outcome.Final is { } final ? JsonNode.Parse(final.GetRawText()) : null,
            }, "executed");
        }

        var result = await Runtime.RunLoopAsync(
            llm, Recipe.Prompt("orchestrator"), input.Task, tools, Execute, config.MaxSteps,
            "submit_report", runtime.CheckRefundId, Recipe.Prompt("reminder"), ct);
        return new MultiAgentResult(result.Status, result.Final, result.Steps, delegations, runtime.Billing.Refunds,
            runtime.Billing.Pending, result.ToolCalls);
    }
}
