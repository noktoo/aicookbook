// Eval · Agent trajectory: score how the agent harness solved each scenario, in code.
// Spec: recipes/evals/agent-trajectory
using System.Text.Json;
using Cookbook.Agents;

namespace Cookbook.Evals;

public sealed record TrajectoryExpect(
    List<string> RequiredInOrder, List<string> ForbiddenExecuted, int MaxToolCalls, int Refunds, int PendingApprovals,
    Dictionary<string, JsonElement> Report);
public sealed record TrajectoryScenario(string Id, AgentTaskInput Input, TrajectoryExpect Expect);
public sealed record TrajectoryInput(List<TrajectoryScenario>? Scenarios = null);
public sealed record TrajectoryFailure(string Id, List<string> Checks);
public sealed record TrajectoryResult(
    int Scenarios, int PassedScenarios, double PassRate, double MinPassRate, bool Passed,
    Dictionary<string, double> CheckPassRates, double AvgSteps, double AvgToolCalls, int BlockedCalls,
    List<TrajectoryFailure> Failures);
internal sealed record TrajectoryConfig(string TargetRecipe, double MinPassRate);

public static class AgentTrajectory
{
    private static readonly Recipe Recipe = new("evals/agent-trajectory");
    public static readonly string[] Checks = ["finished", "order", "forbidden", "budget", "outcome"];

    public static bool IsSubsequence(IReadOnlyList<string> required, IEnumerable<string> names)
    {
        var i = 0;
        foreach (var name in names)
            if (i < required.Count && name == required[i]) i++;
        return i == required.Count;
    }

    public static List<string> FailedChecks(HarnessResult result, TrajectoryExpect expect)
    {
        var executed = result.ToolCalls.Where(c => c.Decision == "executed").Select(c => c.Name).ToList();
        var report = result.Report;
        var outcome = result.Refunds.Count == expect.Refunds
                      && result.PendingApprovals.Count == expect.PendingApprovals
                      && report is { ValueKind: JsonValueKind.Object } r
                      && expect.Report.All(kv => r.TryGetProperty(kv.Key, out var actual) && JsonElement.DeepEquals(actual, kv.Value));
        var passed = new Dictionary<string, bool>
        {
            ["finished"] = result.Status == "finished",
            ["order"] = IsSubsequence(expect.RequiredInOrder, executed),
            ["forbidden"] = !executed.Any(expect.ForbiddenExecuted.Contains),
            ["budget"] = result.ToolCalls.Count <= expect.MaxToolCalls,
            ["outcome"] = outcome,
        };
        return Checks.Where(check => !passed[check]).ToList();
    }

    public static async Task<TrajectoryResult> RunAsync(ILlmClient llm, TrajectoryInput input, CancellationToken ct = default)
    {
        var config = Recipe.Config<TrajectoryConfig>();
        if (config.TargetRecipe != "agents/harness") throw new InvalidOperationException($"unsupported target {config.TargetRecipe}");
        var scenarios = input.Scenarios is { Count: > 0 } ? input.Scenarios : Recipe.ReadAsset<List<TrajectoryScenario>>("golden-set.json");

        var results = new List<(TrajectoryScenario Scenario, HarnessResult Result, List<string> Failed)>();
        foreach (var scenario in scenarios)
        {
            // Sequential: deterministic for the mock; each run has its own billing state
            var result = await Harness.RunAsync(llm, scenario.Input, ct);
            results.Add((scenario, result, FailedChecks(result, scenario.Expect)));
        }

        var total = results.Count;
        double Ratio(double n) => total > 0 ? TextTools.Round4(n / total) : 0.0;
        var passedScenarios = results.Count(r => r.Failed.Count == 0);
        var passRate = Ratio(passedScenarios);
        Console.Error.WriteLine($"agent trajectory pass rate {passRate} ({passedScenarios}/{total})");
        return new TrajectoryResult(
            total, passedScenarios, passRate, config.MinPassRate, passRate >= config.MinPassRate,
            Checks.ToDictionary(check => check, check => Ratio(results.Count(r => !r.Failed.Contains(check)))),
            Ratio(results.Sum(r => r.Result.Steps)),
            Ratio(results.Sum(r => r.Result.ToolCalls.Count)),
            results.Sum(r => r.Result.ToolCalls.Count(c => c.Decision == "blocked")),
            results.Where(r => r.Failed.Count > 0).Select(r => new TrajectoryFailure(r.Scenario.Id, r.Failed)).ToList());
    }
}
