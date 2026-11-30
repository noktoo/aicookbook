// Building block 05 · Control: the LLM classifies, code decides. Spec: recipes/building-blocks/05-control
namespace Cookbook.Blocks;

public sealed record ControlInput(string Input);
public sealed record IntentClassification(string Intent, double Confidence, string Reasoning);
public sealed record ControlResult(string Intent, double Confidence, string HandledBy, string? Response);

public static class Control
{
    private static readonly Recipe Recipe = new("building-blocks/05-control");

    public static async Task<ControlResult> RunAsync(ILlmClient llm, ControlInput input, CancellationToken ct = default)
    {
        var text = input.Input;
        var intent = await llm.AskAsync<IntentClassification>(Recipe, Recipe.Prompt("classify.system"), text, "intent_classification", ct);

        // Plain code decides what happens next; only questions need another LLM call
        switch (intent.Intent)
        {
            case "question":
                var turn = await llm.ChatAsync(Recipe.Prompt("answer.system"), [ChatMessage.User(text)], cancellationToken: ct);
                return new ControlResult(intent.Intent, intent.Confidence, "llm", turn.Text);
            case "request":
                return new ControlResult(intent.Intent, intent.Confidence, "code", $"Processing your request: {text}");
            default:
                return new ControlResult(intent.Intent, intent.Confidence, "code",
                    $"I understand your concern about: {text}. Let me escalate this.");
        }
    }
}
