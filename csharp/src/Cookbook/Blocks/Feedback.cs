// Building block 07 · Feedback: human approval, asynchronous. Spec: recipes/building-blocks/07-feedback
namespace Cookbook.Blocks;

public sealed record Decision(bool Approved, string? Comment = null);
public sealed record FeedbackInput(string Request, IReadOnlyList<Decision>? Decisions = null);
public sealed record Review(bool Approved, string Comment);
public sealed record FeedbackResult(string Status, string Draft, int Revisions, IReadOnlyList<Review> Reviews);

internal sealed record FeedbackConfig(int MaxRevisions);

public static class Feedback
{
    private static readonly Recipe Recipe = new("building-blocks/07-feedback");

    public static async Task<FeedbackResult> RunAsync(ILlmClient llm, FeedbackInput input, CancellationToken ct = default)
    {
        var system = Recipe.Prompt("system");
        var decisions = input.Decisions ?? Array.Empty<Decision>();
        var maxRevisions = Recipe.Config<FeedbackConfig>().MaxRevisions;
        var draft = (await llm.ChatAsync(system, [ChatMessage.User(input.Request)], cancellationToken: ct)).Text ?? "";
        var revisions = 0;
        var reviews = new List<Review>();

        while (true)
        {
            // No decision yet: hand back and resume later, never block waiting for a human
            if (reviews.Count == decisions.Count) return new FeedbackResult("pending_approval", draft, revisions, reviews);
            var decision = decisions[reviews.Count];
            reviews.Add(new Review(decision.Approved, decision.Comment ?? ""));
            if (decision.Approved) return new FeedbackResult("approved", draft, revisions, reviews);
            if (revisions == maxRevisions) return new FeedbackResult("rejected", draft, revisions, reviews);

            draft = (await llm.ChatAsync(system,
            [
                ChatMessage.User(input.Request),
                ChatMessage.Assistant(draft),
                ChatMessage.User(Recipe.Prompt("revise.user", new Dictionary<string, object> { ["comment"] = decision.Comment ?? "" })),
            ], cancellationToken: ct)).Text ?? "";
            revisions++;
        }
    }
}
