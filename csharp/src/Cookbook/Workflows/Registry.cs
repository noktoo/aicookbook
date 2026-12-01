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
            ["bb-01-intelligence"] = Wrap<Blocks.IntelligenceInput, Blocks.IntelligenceResult>(Blocks.Intelligence.RunAsync),
            ["bb-02-memory"] = Wrap<Blocks.MemoryInput, Blocks.MemoryResult>(Blocks.Memory.RunAsync),
            ["bb-03-tools"] = Wrap<Blocks.ToolsInput, Blocks.ToolsResult>(Blocks.Tools.RunAsync),
            ["bb-04-validation"] = Wrap<Blocks.ValidationInput, Blocks.ValidationResult>(Blocks.Validation.RunAsync),
            ["bb-05-control"] = Wrap<Blocks.ControlInput, Blocks.ControlResult>(Blocks.Control.RunAsync),
            ["bb-06-recovery"] = Wrap<Blocks.RecoveryInput, Blocks.RecoveryResult>(Blocks.Recovery.RunAsync),
            ["bb-07-feedback"] = Wrap<Blocks.FeedbackInput, Blocks.FeedbackResult>(Blocks.Feedback.RunAsync),
            ["bb-08-streaming"] = Wrap<Blocks.StreamingInput, Blocks.StreamingResult>((llm, input, ct) => Blocks.Streaming.RunAsync(llm, input, ct)),
            ["mcp-agent"] = Wrap<Mcp.McpAgentInput, Mcp.McpAgentResult>(Mcp.Agent.RunAsync),
            ["kb-agentic-rag"] = Wrap<Knowledge.AgenticRagInput, Knowledge.AgenticRagResult>(Knowledge.AgenticRag.RunAsync),
            ["kb-hybrid-retrieval"] = Wrap<Knowledge.HybridInput, Knowledge.HybridResult>(Knowledge.HybridRetrieval.RunAsync),
            ["eval-retrieval-quality"] = Wrap<Evals.RetrievalQualityInput, Evals.RetrievalQualityResult>(Evals.RetrievalQuality.RunAsync),
            ["eval-agent-trajectory"] = Wrap<Evals.TrajectoryInput, Evals.TrajectoryResult>(Evals.AgentTrajectory.RunAsync),
            ["agent-harness"] = Wrap<Agents.AgentTaskInput, Agents.HarnessResult>(Agents.Harness.RunAsync),
            ["agent-multi-agent"] = Wrap<Agents.AgentTaskInput, Agents.MultiAgentResult>(Agents.MultiAgent.RunAsync),
            ["ctx-web-research"] = Wrap<Context.WebResearchInput, Context.WebResearchResult>(Context.WebResearch.RunAsync),
            ["ctx-untrusted-content"] = Wrap<Context.UntrustedInput, Context.UntrustedResult>(Context.UntrustedContent.RunAsync),
        };

    /// <summary>Maps a registry id to its asset folder: eval-* -> evals/*, bb-* -> building-blocks/*, mcp-* -> mcp/*, kb-* -> knowledge/*, agent-* -> agents/*, ctx-* -> context/*, else workflows/*.</summary>
    public static string RecipePath(string id) =>
        id.StartsWith("eval-", StringComparison.Ordinal) ? $"evals/{id["eval-".Length..]}"
        : id.StartsWith("bb-", StringComparison.Ordinal) ? $"building-blocks/{id["bb-".Length..]}"
        : id.StartsWith("ctx-", StringComparison.Ordinal) ? $"context/{id["ctx-".Length..]}"
        : id.StartsWith("agent-", StringComparison.Ordinal) ? $"agents/{id["agent-".Length..]}"
        : id.StartsWith("kb-", StringComparison.Ordinal) ? $"knowledge/{id["kb-".Length..]}"
        : id.StartsWith("mcp-", StringComparison.Ordinal) ? $"mcp/{id["mcp-".Length..]}"
        : $"workflows/{id}";
}
