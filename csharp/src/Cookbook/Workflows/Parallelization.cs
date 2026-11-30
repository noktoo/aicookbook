// 03 · Parallelization: independent guardrails run concurrently. Spec: recipes/workflows/03-parallelization
namespace Cookbook.Workflows;

public static class Parallelization
{
    private static readonly Recipe Recipe = new("workflows/03-parallelization");

    public static async Task<ParallelizationResult> RunAsync(ILlmClient llm, ParallelizationInput input, CancellationToken ct = default)
    {
        Task<T> Check<T>(string name) => llm.AskAsync<T>(Recipe, Recipe.Prompt($"{name}.system"), input.UserInput, name, ct);

        // Both checks are independent: total latency ~ the slower one, not the sum
        var calendarTask = Check<CalendarValidation>("calendar_validation");
        var securityTask = Check<SecurityCheck>("security_check");
        await Task.WhenAll(calendarTask, securityTask);
        var (calendar, security) = (calendarTask.Result, securityTask.Result);

        var valid = calendar.IsCalendarRequest
                    && calendar.ConfidenceScore >= Recipe.Config<ThresholdConfig>().ConfidenceThreshold
                    && security.IsSafe;
        if (!valid) Console.Error.WriteLine($"validation failed: {calendar} {security}");
        return new ParallelizationResult(valid, calendar, security);
    }
}
