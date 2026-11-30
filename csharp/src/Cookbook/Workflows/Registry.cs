// Registry: recipe id -> run(llm, input JSON) -> result JSON
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Cookbook.Workflows;

public static class Registry
{
    private static Func<ILlmClient, JsonObject, CancellationToken, Task<JsonNode?>> Wrap<TIn, TOut>(
        Func<ILlmClient, TIn, CancellationToken, Task<TOut>> run) =>
        async (llm, input, ct) => Json.ToNode(await run(llm, input.Deserialize<TIn>(Json.Options)!, ct));

    public static readonly IReadOnlyDictionary<string, Func<ILlmClient, JsonObject, CancellationToken, Task<JsonNode?>>> Workflows =
        new Dictionary<string, Func<ILlmClient, JsonObject, CancellationToken, Task<JsonNode?>>>
        {
            ["01-prompt-chaining"] = Wrap<PromptChainingInput, PromptChainingResult>(PromptChaining.RunAsync),
            ["02-routing"] = Wrap<RoutingInput, RoutingResult>(Routing.RunAsync),
            ["03-parallelization"] = Wrap<ParallelizationInput, ParallelizationResult>(Parallelization.RunAsync),
            ["04-orchestrator-workers"] = Wrap<OrchestratorInput, OrchestratorResult>(OrchestratorWorkers.RunAsync),
            ["05-evaluator-optimizer"] = Wrap<EvaluatorOptimizerInput, EvaluatorOptimizerResult>(EvaluatorOptimizer.RunAsync),
            ["eval-routing-accuracy"] = Wrap<Evals.EvalInput, Evals.EvalResult>(Evals.RoutingAccuracy.RunAsync),
        };

    /// <summary>Maps a registry id to its asset folder: eval-* -> evals/*, everything else -> workflows/*.</summary>
    public static string RecipePath(string id) =>
        id.StartsWith("eval-", StringComparison.Ordinal) ? $"evals/{id["eval-".Length..]}" : $"workflows/{id}";
}
