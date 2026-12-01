// 05 · Evaluator-optimizer: generate, check, give feedback, repeat. Spec: recipes/workflows/05-evaluator-optimizer
namespace Cookbook.Workflows;

public sealed record EvaluatorOptimizerInput(string Task, IReadOnlyList<string> Criteria, int? MaxWords = null);
public sealed record Draft(string Content, string Notes);
public sealed record Evaluation(string Status, string Feedback, IReadOnlyList<string> Issues);
public sealed record Attempt(Draft Draft, string EvaluatedBy, Evaluation Evaluation);
public sealed record EvaluatorOptimizerResult(string Status, int Iterations, string Final, IReadOnlyList<Attempt> History);

internal sealed record IterationConfig(int MaxIterations);

public static class EvaluatorOptimizer
{
    private static readonly Recipe Recipe = new("workflows/05-evaluator-optimizer");

    /// <summary>Deterministic checks in code. Returns an evaluation if a rule fails, otherwise null.</summary>
    private static Evaluation? RuleCheck(string content, int? maxWords)
    {
        var words = content.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries).Length;
        return maxWords is { } max && words > max
            ? new Evaluation("NEEDS_IMPROVEMENT", $"The text has {words} words; the limit is {max}. Shorten it.", [$"At most {max} words"])
            : null;
    }

    private static string FormatAttempts(IReadOnlyList<Attempt> history) =>
        history.Count == 0
            ? "None yet."
            : string.Join("\n\n", history.Select((h, i) => $"Attempt {i + 1}:\n{h.Draft.Content}\nFeedback: {h.Evaluation.Feedback}"));

    public static async Task<EvaluatorOptimizerResult> RunAsync(ILlmClient llm, EvaluatorOptimizerInput input, CancellationToken ct = default)
    {
        var criteria = string.Join("\n", input.Criteria.Select(c => $"- {c}"));
        var history = new List<Attempt>();
        var maxIterations = Recipe.Config<IterationConfig>().MaxIterations;

        for (var iteration = 1; iteration <= maxIterations; iteration++)
        {
            // Generate, with all earlier attempts and their feedback
            var draft = await llm.AskAsync<Draft>(Recipe, Recipe.Prompt("generator.system"),
                Recipe.Prompt("generator.user", new Dictionary<string, object>
                {
                    ["task"] = input.Task,
                    ["criteria"] = criteria,
                    ["previous_attempts"] = FormatAttempts(history),
                }), "draft", ct);

            // Cheap rule checks first; the LLM evaluator only judges what code cannot
            var evaluation = RuleCheck(draft.Content, input.MaxWords);
            var evaluatedBy = "rule";
            if (evaluation is null)
            {
                evaluation = await llm.AskAsync<Evaluation>(Recipe, Recipe.Prompt("evaluator.system"),
                    Recipe.Prompt("evaluator.user", new Dictionary<string, object>
                    {
                        ["task"] = input.Task,
                        ["criteria"] = criteria,
                        ["draft"] = draft.Content,
                    }), "evaluation", ct);
                evaluatedBy = "llm";
            }

            history.Add(new Attempt(draft, evaluatedBy, evaluation));
            Console.Error.WriteLine($"iteration {iteration}: {evaluation.Status} ({evaluatedBy})");
            if (evaluation.Status == "PASS") return new EvaluatorOptimizerResult("accepted", iteration, draft.Content, history);
        }

        Console.Error.WriteLine("max iterations reached without PASS");
        return new EvaluatorOptimizerResult("max_iterations_reached", history.Count, history[^1].Draft.Content, history);
    }
}
