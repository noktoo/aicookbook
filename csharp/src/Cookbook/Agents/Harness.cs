// Agent harness: one agent with a runtime (knowledge base + billing API), policy hooks, budgets and a
// validated structured report. Spec: recipes/agents/harness
using System.Text.Json;

namespace Cookbook.Agents;

public sealed record AgentTaskInput(string Task);
public sealed record HarnessResult(
    string Status, JsonElement? Report, int Steps, List<IssuedRefund> Refunds, List<PendingApproval> PendingApprovals,
    List<LoggedCall> ToolCalls);

public sealed record HarnessConfig(
    string KnowledgeDir, List<string> FileTools, int MaxSteps, int MaxToolCalls, int MaxToolResultChars, int AutoRefundLimit)
    : IRuntimeConfig;

public static class Harness
{
    private static readonly Recipe Recipe = new("agents/harness");

    public static async Task<HarnessResult> RunAsync(ILlmClient llm, AgentTaskInput input, CancellationToken ct = default)
    {
        var config = Recipe.Config<HarnessConfig>();
        var runtime = new Runtime(config, Recipe.Root);
        var tools = runtime.Tools([.. config.FileTools, "check_payment_gateway", "issue_refund"]);
        tools.AddRange(Recipe.ReadAsset<List<ToolDefinition>>("tools.json"));
        var outcome = await Runtime.RunLoopAsync(
            llm, Recipe.Prompt("system"), input.Task, tools, runtime.ExecuteAsync, config.MaxSteps,
            "submit_report", runtime.CheckRefundId, Recipe.Prompt("reminder"), ct);
        return new HarnessResult(outcome.Status, outcome.Final, outcome.Steps, runtime.Billing.Refunds, runtime.Billing.Pending, outcome.ToolCalls);
    }
}
