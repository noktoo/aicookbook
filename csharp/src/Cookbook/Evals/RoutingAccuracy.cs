// Eval · Routing accuracy: score the 02-routing router against a golden set. Spec: recipes/evals/routing-accuracy
using Cookbook.Workflows;

namespace Cookbook.Evals;

public sealed record EvalCaseInput(string UserInput);
public sealed record EvalCase(string Id, EvalCaseInput Input, string Expected);
public sealed record EvalInput(IReadOnlyList<EvalCase>? Cases = null, bool Batch = false);
public sealed record LabelScore(double? Precision, double? Recall, int Support);
public sealed record EvalFailure(string Id, string Expected, string Predicted, double Confidence);
public sealed record EvalResult(int Total, int Correct, double Accuracy, double MinAccuracy, bool Passed,
    IReadOnlyDictionary<string, LabelScore> PerLabel, IReadOnlyList<EvalFailure> Failures);

internal sealed record EvalConfig(string TargetRecipe, string TargetPrompt, string TargetSchema,
    IReadOnlyList<string> Labels, double MinAccuracy);

public static class RoutingAccuracy
{
    private static readonly Recipe Recipe = new("evals/routing-accuracy");

    private static double? Ratio(int numerator, int denominator) => denominator == 0 ? null : (double)numerator / denominator;

    public static async Task<EvalResult> RunAsync(ILlmClient llm, EvalInput input, CancellationToken ct = default)
    {
        var config = Recipe.Config<EvalConfig>();
        var target = new Recipe(config.TargetRecipe);
        var system = target.Prompt(config.TargetPrompt);
        var cases = input.Cases is { Count: > 0 } ? input.Cases : Recipe.ReadAsset<List<EvalCase>>("golden-set.json");

        var results = new List<(EvalCase Case, CalendarRequestType Route)>();
        if (input.Batch)
        {
            // Batch API: about half the price, results within 24 h; for large golden sets and nightly runs
            var schema = target.Schema(config.TargetSchema);
            var items = await llm.CompleteJsonBatchAsync(
                cases.Select(c => new BatchRequest(c.Id, system, c.Input.UserInput, config.TargetSchema, schema)).ToList(), ct);
            for (var i = 0; i < cases.Count; i++)
            {
                var route = items[i].Value is { } value
                    ? Json.Deserialize<CalendarRequestType>(value)
                    : new CalendarRequestType($"error:{items[i].Error}", 0, "");
                results.Add((cases[i], route));
            }
        }
        else
        {
            // Sequential on purpose: deterministic order for the mock, gentle on rate limits
            foreach (var evalCase in cases)
            {
                var route = await llm.AskAsync<CalendarRequestType>(target, system, evalCase.Input.UserInput, config.TargetSchema, ct);
                results.Add((evalCase, route));
            }
        }

        var correct = results.Count(r => r.Route.RequestType == r.Case.Expected);
        var perLabel = config.Labels.ToDictionary(label => label, label =>
        {
            var tp = results.Count(r => r.Route.RequestType == label && r.Case.Expected == label);
            var predicted = results.Count(r => r.Route.RequestType == label);
            var support = results.Count(r => r.Case.Expected == label);
            return new LabelScore(Ratio(tp, predicted), Ratio(tp, support), support);
        });

        var accuracy = results.Count == 0 ? 0 : (double)correct / results.Count;
        Console.Error.WriteLine($"routing accuracy {accuracy:F3} ({correct}/{results.Count})");
        return new EvalResult(results.Count, correct, accuracy, config.MinAccuracy, accuracy >= config.MinAccuracy, perLabel,
            results.Where(r => r.Route.RequestType != r.Case.Expected)
                .Select(r => new EvalFailure(r.Case.Id, r.Case.Expected, r.Route.RequestType, r.Route.ConfidenceScore))
                .ToList());
    }
}
