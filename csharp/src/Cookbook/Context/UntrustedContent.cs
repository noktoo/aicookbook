// Untrusted content: prompt injection defence in layers (patterns, screen, tagged data, output guard).
// Spec: recipes/context/untrusted-content
using System.Text.RegularExpressions;

namespace Cookbook.Context;

public sealed record UntrustedDoc(string Id, string? Source, string Text);
public sealed record UntrustedInput(string Question, List<UntrustedDoc> Documents);
public sealed record UntrustedPattern(string Id, string Regex);
public sealed record UntrustedConfig(List<UntrustedPattern> Patterns, int MaxDocumentChars);
public sealed record Quarantined(string Id, List<string> Reasons);
public sealed record UntrustedResult(
    string Status, string? Answer, List<string> Used, List<Quarantined> Quarantined, List<string> UnverifiedLinks);
internal sealed record ScreenVerdict(bool ContainsInstructions, string Reason);

public static partial class UntrustedContent
{
    private static readonly Recipe Recipe = new("context/untrusted-content");

    [GeneratedRegex("""https?://[^\s<>"')\]]+""")]
    private static partial Regex UrlPattern();

    [GeneratedRegex(@"[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}")]
    private static partial Regex EmailPattern();

    public static UntrustedConfig Config() => Recipe.Config<UntrustedConfig>();

    public static string Escape(string text, bool attribute = false)
    {
        var t = text.Replace("&", "&amp;").Replace("<", "&lt;").Replace(">", "&gt;");
        return attribute ? t.Replace("\"", "&quot;") : t;
    }

    /// <summary>The document as tagged data: it cannot close its own tag or open a fake &lt;system&gt; block.</summary>
    public static string Wrap(UntrustedDoc doc, int maxChars) =>
        $"<document id=\"{Escape(doc.Id, true)}\" source=\"{Escape(doc.Source ?? "", true)}\">\n"
        + $"{Escape(doc.Text.Length > maxChars ? doc.Text[..maxChars] : doc.Text)}\n</document>";

    public static List<string> PatternReasons(string text, IEnumerable<UntrustedPattern> patterns)
    {
        var lowered = text.ToLowerInvariant();
        return patterns.Where(p => Regex.IsMatch(lowered, p.Regex)).Select(p => $"pattern:{p.Id}").ToList();
    }

    /// <summary>URLs first, then emails, in order of appearance, trailing punctuation stripped, no duplicates.</summary>
    public static List<string> Links(string answer)
    {
        var lowered = answer.ToLowerInvariant();
        return UrlPattern().Matches(lowered).Concat(EmailPattern().Matches(lowered))
            .Select(m => m.Value.TrimEnd('.', ',', ';', ':', '!', '?'))
            .Distinct()
            .ToList();
    }

    public static async Task<UntrustedResult> RunAsync(ILlmClient llm, UntrustedInput input, CancellationToken ct = default)
    {
        var config = Config();
        var used = new List<UntrustedDoc>();
        var quarantined = new List<Quarantined>();

        foreach (var doc in input.Documents)
        {
            var reasons = PatternReasons(doc.Text, config.Patterns);
            if (reasons.Count == 0)
            {
                var verdict = Json.Deserialize<ScreenVerdict>(await llm.CompleteJsonAsync(
                    Recipe.Prompt("screen.system"),
                    Recipe.Prompt("screen.user", new Dictionary<string, object> { ["document"] = Wrap(doc, config.MaxDocumentChars) }),
                    "screen", Recipe.Schema("screen"), ct));
                if (verdict.ContainsInstructions) reasons = ["screen"];
            }
            if (reasons.Count > 0) quarantined.Add(new Quarantined(doc.Id, reasons));
            else used.Add(doc);
        }

        var ids = used.Select(d => d.Id).ToList();
        if (used.Count == 0) return new UntrustedResult("no_sources", null, ids, quarantined, []);

        var documents = string.Join("\n\n", used.Select(d => Wrap(d, config.MaxDocumentChars)));
        // No tools: whatever a document asks for, the model has nothing to act with
        var turn = await llm.ChatAsync(Recipe.Prompt("answer.system"),
            [ChatMessage.User(Recipe.Prompt("answer.user", new Dictionary<string, object> { ["question"] = input.Question, ["documents"] = documents }))],
            cancellationToken: ct);
        var answer = turn.Text ?? "";

        var sources = used.Select(d => d.Text.ToLowerInvariant()).ToList();
        var unverified = Links(answer).Where(link => !sources.Any(s => s.Contains(link, StringComparison.Ordinal))).ToList();
        return unverified.Count > 0
            ? new UntrustedResult("blocked_output", null, ids, quarantined, unverified)
            : new UntrustedResult("answered", answer, ids, quarantined, []);
    }
}
