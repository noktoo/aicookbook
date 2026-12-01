// Building block 08 · Streaming: the answer as text deltas. Spec: recipes/building-blocks/08-streaming
namespace Cookbook.Blocks;

public sealed record StreamingInput(string Prompt);
public sealed record StreamingResult(string Answer, int Chunks);

public static class Streaming
{
    private static readonly Recipe Recipe = new("building-blocks/08-streaming");

    /// <summary>The deltas, for callers that forward them (SSE, a terminal).</summary>
    public static IAsyncEnumerable<string> Stream(ILlmClient llm, StreamingInput input, CancellationToken ct = default) =>
        llm.StreamTextAsync(Recipe.Prompt("system"), [ChatMessage.User(input.Prompt)], ct);

    public static async Task<StreamingResult> RunAsync(ILlmClient llm, StreamingInput input, CancellationToken ct = default) =>
        await RunAsync(llm, input, null, ct);

    public static async Task<StreamingResult> RunAsync(ILlmClient llm, StreamingInput input, Action<string>? onDelta, CancellationToken ct = default)
    {
        var parts = new List<string>();
        await foreach (var delta in Stream(llm, input, ct))
        {
            parts.Add(delta);
            onDelta?.Invoke(delta);
        }
        return new StreamingResult(string.Concat(parts), parts.Count);
    }
}
