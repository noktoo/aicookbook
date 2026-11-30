// 01 · Prompt chaining: extract -> gate -> parse -> confirm. Spec: recipes/workflows/01-prompt-chaining
using System.Text.Json;

namespace Cookbook.Workflows;

public static class PromptChaining
{
    private static readonly Recipe Recipe = new("workflows/01-prompt-chaining");

    public static async Task<PromptChainingResult> RunAsync(ILlmClient llm, PromptChainingInput input, CancellationToken ct = default)
    {
        var config = Recipe.Config<ChainingConfig>();
        var today = input.Today ?? Recipe.TodayText();

        // Step 1: is this a calendar event at all?
        var extraction = await llm.AskAsync<EventExtraction>(Recipe,
            Recipe.Prompt("extract.system", new Dictionary<string, object> { ["today"] = today }),
            input.UserInput, "event_extraction", ct);

        // Gate: plain code decides whether the chain continues
        if (!extraction.IsCalendarEvent || extraction.ConfidenceScore < config.ConfidenceThreshold)
        {
            Console.Error.WriteLine($"gate failed: {extraction}");
            return new PromptChainingResult("rejected", extraction, null, null);
        }

        // Step 2: structured event details
        var details = await llm.AskAsync<EventDetails>(Recipe,
            Recipe.Prompt("parse.system", new Dictionary<string, object> { ["today"] = today }),
            extraction.Description, "event_details", ct);

        // Step 3: user-facing confirmation, based on step 2's output
        var confirmation = await llm.AskAsync<EventConfirmation>(Recipe,
            Recipe.Prompt("confirm.system", new Dictionary<string, object> { ["assistant_name"] = config.AssistantName }),
            JsonSerializer.Serialize(details, Json.Options), "event_confirmation", ct);

        return new PromptChainingResult("accepted", extraction, details, confirmation);
    }
}
