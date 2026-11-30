// Building block 06 · Recovery: retry transient errors, degrade or fall back. Spec: recipes/building-blocks/06-recovery
namespace Cookbook.Blocks;

public sealed record RecoveryInput(string Text);
public sealed record UserInfo(string Name, string Email, int? Age);
public sealed record RecoveryResult(string Status, int Attempts, string Message, UserInfo? Data, IReadOnlyList<string> Errors);

internal sealed record RecoveryConfig(int MaxAttempts, int BackoffMs, string FallbackMessage);

public static class Recovery
{
    private static readonly Recipe Recipe = new("building-blocks/06-recovery");

    public static async Task<RecoveryResult> RunAsync(ILlmClient llm, RecoveryInput input, CancellationToken ct = default)
    {
        var config = Recipe.Config<RecoveryConfig>();
        var errors = new List<string>();

        for (var attempt = 1; ; attempt++)
        {
            UserInfo data;
            try
            {
                data = await llm.AskAsync<UserInfo>(Recipe, Recipe.Prompt("system"), input.Text, "user_info", ct);
            }
            catch (LlmException error)
            {
                errors.Add(error.Code);
                if (!error.Retryable || attempt == config.MaxAttempts)
                {
                    Console.Error.WriteLine($"giving up after {attempt} attempt(s): {error.Code}");
                    return new RecoveryResult("fallback", attempt, config.FallbackMessage, null, errors);
                }
                var delay = TimeSpan.FromMilliseconds(config.BackoffMs * Math.Pow(2, attempt - 1));
                Console.Error.WriteLine($"retryable error {error.Code}, retrying in {delay.TotalMilliseconds}ms");
                await Task.Delay(delay, ct);
                continue;
            }

            // Success, but optional data may be missing: degrade instead of failing
            return data.Age is null
                ? new RecoveryResult("degraded", attempt, $"User {data.Name} has email {data.Email}", data, errors)
                : new RecoveryResult("ok", attempt, $"{data.Name} is {data.Age} years old", data, errors);
        }
    }
}
