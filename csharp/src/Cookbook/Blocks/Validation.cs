// Building block 04 · Validation: structured output plus semantic checks in code. Spec: recipes/building-blocks/04-validation
namespace Cookbook.Blocks;

public sealed record ValidationInput(string Input);
public sealed record TaskResult(string Task, bool Completed, int Priority);
public sealed record ValidationResult(string Status, int Attempts, TaskResult Result, IReadOnlyList<string> Errors);

internal sealed record ValidationConfig(int MaxAttempts, int MinPriority, int MaxPriority);

public static class Validation
{
    private static readonly Recipe Recipe = new("building-blocks/04-validation");

    /// <summary>What the schema cannot express: non-empty text and value ranges.</summary>
    internal static List<string> Validate(TaskResult result, ValidationConfig config)
    {
        var errors = new List<string>();
        if (string.IsNullOrWhiteSpace(result.Task)) errors.Add("task must not be empty");
        if (result.Priority < config.MinPriority || result.Priority > config.MaxPriority)
            errors.Add($"priority must be between {config.MinPriority} and {config.MaxPriority} (got {result.Priority})");
        return errors;
    }

    public static async Task<ValidationResult> RunAsync(ILlmClient llm, ValidationInput input, CancellationToken ct = default)
    {
        var config = Recipe.Config<ValidationConfig>();
        var system = Recipe.Prompt("system");
        var user = input.Input;
        TaskResult result = null!;
        List<string> errors = [];

        for (var attempt = 1; attempt <= config.MaxAttempts; attempt++)
        {
            result = await llm.AskAsync<TaskResult>(Recipe, system, user, "task_result", ct);
            errors = Validate(result, config);
            if (errors.Count == 0) return new ValidationResult("valid", attempt, result, []);
            // Repair: same input, plus what was wrong
            user = Recipe.Prompt("retry.user", new Dictionary<string, object>
            {
                ["input"] = input.Input,
                ["errors"] = string.Join("; ", errors),
            });
        }
        return new ValidationResult("invalid", config.MaxAttempts, result, errors);
    }
}
