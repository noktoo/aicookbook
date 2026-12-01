// Agentic RAG: the model searches the notes itself (list_files, grep, read_file) and submits a cited answer.
// Spec: recipes/knowledge/agentic-rag
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Cookbook.Blocks;

namespace Cookbook.Knowledge;

public sealed record AgenticRagInput(string Question);
public sealed record Citation(string File, int Line, string Quote);
public sealed record AgenticRagResult(
    string Status, string? Answer, IReadOnlyList<Citation> Citations, bool Grounded, int Steps, IReadOnlyList<ExecutedTool> ToolCalls);

public sealed record AgenticRagConfig(
    string NotesDir, int MaxSteps, int MaxPatternLength, int GrepDefaultResults, int GrepMaxResults, int GrepMaxContext, int ReadMaxLines);

/// <summary>The tools over one notes folder. Every result is a JSON object; errors are { "error" }, never exceptions.</summary>
public sealed partial class NotesTools
{
    private static readonly TimeSpan RegexTimeout = TimeSpan.FromSeconds(1);
    private readonly AgenticRagConfig _config;

    public string Root { get; }

    public NotesTools(string root, AgenticRagConfig config)
    {
        var full = Path.GetFullPath(root);
        Root = Path.TrimEndingDirectorySeparator(new DirectoryInfo(full).ResolveLinkTarget(true)?.FullName ?? full);
        _config = config;
    }

    private static JsonObject Error(string message) => new() { ["error"] = message };

    private static List<string> SplitLines(string text)
    {
        var lines = text.Replace("\r\n", "\n").Split('\n').ToList();
        if (lines.Count > 0 && lines[^1] == "") lines.RemoveAt(lines.Count - 1);
        return lines;
    }

    // Markdown emphasis and code marks are ignored when comparing quotes
    private static string Normalize(string text) => Whitespace().Replace(text.Replace("*", "").Replace("`", ""), " ").Trim();

    private static Regex GlobRegex(string pattern)
    {
        var body = new StringBuilder();
        foreach (var c in pattern) body.Append(c switch { '*' => ".*", '?' => ".", _ => Regex.Escape(c.ToString()) });
        return new Regex($"^{body}$", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
    }

    private List<string> Files() =>
        Directory.EnumerateFiles(Root).Select(f => Path.GetFileName(f)).Order(StringComparer.Ordinal).ToList();

    /// <summary>Sandbox: the model supplies the path, code decides whether it is allowed.</summary>
    private string? ResolvePath(string path)
    {
        if (string.IsNullOrEmpty(path)) return null;
        var target = Path.GetFullPath(Path.Combine(Root, path));
        if (File.Exists(target)) target = new FileInfo(target).ResolveLinkTarget(true)?.FullName ?? target;
        return string.Equals(Path.GetDirectoryName(target), Root, StringComparison.Ordinal) ? target : null;
    }

    private (List<string>? Lines, JsonObject? Error) ReadLines(string path)
    {
        var target = ResolvePath(path);
        if (target is null) return (null, Error($"path is outside the notes directory: {path}"));
        if (!File.Exists(target)) return (null, Error($"file not found: {path}"));
        return (SplitLines(File.ReadAllText(target, Encoding.UTF8)), null);
    }

    public JsonObject ListFiles(string? pattern = null)
    {
        var glob = string.IsNullOrEmpty(pattern) ? "*.md" : pattern;
        if (glob.Contains('/') || glob.Contains('\\') || glob.Contains(".."))
            return Error("pattern must be a file name glob without path separators");
        var rx = GlobRegex(glob);
        return new JsonObject { ["files"] = new JsonArray(Files().Where(f => rx.IsMatch(f)).Select(f => (JsonNode)f).ToArray()) };
    }

    public JsonObject Grep(string pattern, int? maxResults = null, int? context = null)
    {
        var c = _config;
        var max = maxResults ?? c.GrepDefaultResults;
        var ctx = context ?? 0;
        if (string.IsNullOrEmpty(pattern)) return Error("pattern must not be empty");
        if (pattern.Length > c.MaxPatternLength) return Error($"pattern must be at most {c.MaxPatternLength} characters");
        if (max < 1 || max > c.GrepMaxResults) return Error($"max_results must be between 1 and {c.GrepMaxResults}");
        if (ctx < 0 || ctx > c.GrepMaxContext) return Error($"context must be between 0 and {c.GrepMaxContext}");
        Regex rx;
        try
        {
            // The timeout bounds catastrophic backtracking of a model-written pattern (ReDoS)
            rx = new Regex(pattern, RegexOptions.IgnoreCase | RegexOptions.CultureInvariant, RegexTimeout);
        }
        catch (ArgumentException)
        {
            return Error($"invalid pattern: {pattern}");
        }

        var output = new JsonArray();
        var found = 0;
        try
        {
            foreach (var name in Files().Where(n => n.EndsWith(".md", StringComparison.Ordinal)))
            {
                var lines = SplitLines(File.ReadAllText(Path.Combine(Root, name), Encoding.UTF8));
                var hits = new List<int>();
                for (var i = 0; i < lines.Count; i++)
                {
                    if (!rx.IsMatch(lines[i])) continue;
                    found++;
                    if (found <= max) hits.Add(i);
                }
                var emitted = new HashSet<int>();
                foreach (var i in hits)
                {
                    for (var j = Math.Max(0, i - ctx); j <= Math.Min(lines.Count - 1, i + ctx); j++)
                    {
                        if (!emitted.Add(j)) continue;
                        var sep = hits.Contains(j) ? ":" : "-";
                        var text = lines[j].Trim();
                        output.Add($"{name}{sep}{j + 1}{sep}" + (text.Length > 0 ? $" {text}" : ""));
                    }
                }
            }
        }
        catch (RegexMatchTimeoutException)
        {
            return Error($"pattern timed out: {pattern}");
        }
        return new JsonObject { ["matches"] = output, ["truncated"] = found > max };
    }

    public JsonObject ReadFile(string path, int? offset = null, int? limit = null)
    {
        var maxLines = _config.ReadMaxLines;
        var start = offset ?? 1;
        var count = limit ?? maxLines;
        var (lines, error) = ReadLines(path);
        if (error is not null) return error;
        if (start < 1) return Error("offset must be 1 or greater");
        if (count < 1 || count > maxLines) return Error($"limit must be between 1 and {maxLines}");
        if (start > lines!.Count) return Error($"offset {start} is past the end of {path} ({lines.Count} lines)");
        var end = Math.Min(start + count - 1, lines.Count);
        var content = string.Join("\n", Enumerable.Range(start, end - start + 1).Select(n => $"{n}: {lines[n - 1]}"));
        return new JsonObject
        {
            ["path"] = path,
            ["total_lines"] = lines.Count,
            ["start"] = start,
            ["end"] = end,
            ["content"] = content,
        };
    }

    /// <summary>Grounding check: every quote must really be in that file at that line.</summary>
    public JsonArray Verify(IReadOnlyList<Citation> citations)
    {
        var problems = new JsonArray();
        for (var index = 0; index < citations.Count; index++)
        {
            var citation = citations[index];
            var reason = Check(citation);
            if (reason is not null)
                problems.Add(new JsonObject { ["index"] = index, ["file"] = citation.File, ["line"] = citation.Line, ["reason"] = reason });
        }
        return problems;
    }

    private string? Check(Citation citation)
    {
        var (lines, error) = ReadLines(citation.File);
        if (error is not null) return "unknown file";
        var quote = Normalize(citation.Quote);
        if (quote.Length == 0) return "empty quote";
        if (citation.Line < 1 || citation.Line > lines!.Count) return "line out of range";
        var span = citation.Quote.Trim().Split('\n').Length;
        var window = Normalize(string.Join(" ", lines.Skip(citation.Line - 1).Take(span)));
        return window.Contains(quote, StringComparison.Ordinal) ? null : "quote not found at that line";
    }

    private static string Text(JsonElement args, string name) =>
        args.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString()! : "";

    private static string? OptionalText(JsonElement args, string name) =>
        args.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    private static int? OptionalInt(JsonElement args, string name) =>
        args.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Number ? v.GetInt32() : null;

    public JsonObject Execute(string name, JsonElement args)
    {
        switch (name)
        {
            case "list_files": return ListFiles(OptionalText(args, "pattern"));
            case "grep": return Grep(Text(args, "pattern"), OptionalInt(args, "max_results"), OptionalInt(args, "context"));
            case "read_file": return ReadFile(Text(args, "path"), OptionalInt(args, "offset"), OptionalInt(args, "limit"));
            case "submit_answer":
                {
                    List<Citation> citations = [];
                    if (args.TryGetProperty("citations", out var list) && list.ValueKind == JsonValueKind.Array)
                        citations = list.Deserialize<List<Citation>>(Json.Options) ?? [];
                    var problems = Verify(citations);
                    return problems.Count > 0
                        ? new JsonObject { ["error"] = "some citations could not be verified; fix or drop them", ["unverified"] = problems }
                        : new JsonObject { ["accepted"] = true };
                }
            default: return Error($"unknown tool: {name}");
        }
    }

    [GeneratedRegex(@"\s+")]
    private static partial Regex Whitespace();
}

public static class AgenticRag
{
    private static readonly Recipe Recipe = new("knowledge/agentic-rag");

    public static NotesTools Tools(string? root = null)
    {
        var config = Recipe.Config<AgenticRagConfig>();
        return new NotesTools(root ?? Path.Combine(Recipe.Root, config.NotesDir), config);
    }

    public static async Task<AgenticRagResult> RunAsync(ILlmClient llm, AgenticRagInput input, CancellationToken ct = default)
    {
        var notes = Tools();
        var system = Recipe.Prompt("system");
        var definitions = Recipe.ReadAsset<List<ToolDefinition>>("tools.json");
        var maxSteps = Recipe.Config<AgenticRagConfig>().MaxSteps;
        var messages = new List<ChatMessage> { ChatMessage.User(input.Question) };
        var executed = new List<ExecutedTool>();

        for (var step = 1; step <= maxSteps; step++)
        {
            var turn = await llm.ChatAsync(system, messages, definitions, ct);
            if (turn.ToolCalls.Count == 0)
            {
                // Prose instead of the answer tool: ask once more for the structured, cited answer
                messages.Add(ChatMessage.Assistant(string.IsNullOrEmpty(turn.Text) ? "(no answer)" : turn.Text));
                messages.Add(ChatMessage.User(Recipe.Prompt("reminder")));
                continue;
            }

            messages.Add(ChatMessage.AssistantToolCalls(turn.Text, turn.ToolCalls));
            JsonElement? final = null;
            foreach (var call in turn.ToolCalls)
            {
                var result = notes.Execute(call.Name, call.Arguments);
                var json = result.ToJsonString();
                Console.Error.WriteLine($"step {step}: {call.Name}({call.Arguments.GetRawText()}) -> {json}");
                executed.Add(new ExecutedTool(call.Name, call.Arguments, JsonSerializer.SerializeToElement(result)));
                messages.Add(ChatMessage.ToolResult(call.Id, json));
                if (call.Name == "submit_answer" && result["accepted"] is not null && final is null) final = call.Arguments;
            }
            if (final is { } answer)
            {
                var citations = answer.GetProperty("citations").Deserialize<List<Citation>>(Json.Options) ?? [];
                return new AgenticRagResult("answered", answer.GetProperty("answer").GetString(), citations,
                    citations.Count > 0, step, executed);
            }
        }

        Console.Error.WriteLine("max steps reached");
        return new AgenticRagResult("max_steps_reached", null, [], false, maxSteps, executed);
    }
}
