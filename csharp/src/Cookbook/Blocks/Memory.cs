// Building block 02 · Memory: the application passes the conversation. Spec: recipes/building-blocks/02-memory
namespace Cookbook.Blocks;

public sealed record MemoryInput(string Message, IReadOnlyList<ChatMessage>? History = null);
public sealed record MemoryResult(string? Answer, IReadOnlyList<ChatMessage> History);

public static class Memory
{
    private static readonly Recipe Recipe = new("building-blocks/02-memory");

    public static async Task<MemoryResult> RunAsync(ILlmClient llm, MemoryInput input, CancellationToken ct = default)
    {
        // The model is stateless: everything it should "remember" is sent again with this call
        var messages = new List<ChatMessage>(input.History ?? Array.Empty<ChatMessage>()) { ChatMessage.User(input.Message) };
        var turn = await llm.ChatAsync(Recipe.Prompt("system"), messages, cancellationToken: ct);
        // Return the updated history; the caller stores it (session, database, cache)
        return new MemoryResult(turn.Text, [.. messages, ChatMessage.Assistant(turn.Text)]);
    }
}
