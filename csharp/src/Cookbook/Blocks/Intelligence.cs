// Building block 01 · Intelligence: one plain LLM call. Spec: recipes/building-blocks/01-intelligence
namespace Cookbook.Blocks;

public sealed record IntelligenceInput(string Prompt);
public sealed record IntelligenceResult(string? Answer);

public static class Intelligence
{
    private static readonly Recipe Recipe = new("building-blocks/01-intelligence");

    public static async Task<IntelligenceResult> RunAsync(ILlmClient llm, IntelligenceInput input, CancellationToken ct = default)
    {
        var turn = await llm.ChatAsync(Recipe.Prompt("system"), [ChatMessage.User(input.Prompt)], cancellationToken: ct);
        return new IntelligenceResult(turn.Text);
    }
}
