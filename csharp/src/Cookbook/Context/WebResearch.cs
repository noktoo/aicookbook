// Web research: internal handbook + web search + page fetch, with a domain allowlist and verified citations.
// Spec: recipes/context/web-research
using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Cookbook.Agents;
using Cookbook.Knowledge;

namespace Cookbook.Context;

public sealed record WebResearchInput(string Question);
public sealed record WebResearchConfig(
    int MaxSteps, List<string> AllowedDomains, int HandbookResults, int SearchResults, int MaxPageChars,
    int FetchTimeoutSeconds, int MaxFetchBytes);
public sealed record SearchResult(string Title, string Url, string Snippet);
public sealed record WebSources(List<string> Handbook, List<string> Web);
public sealed record WebResearchResult(
    string Status, string? Answer, JsonElement Citations, bool Grounded, int Steps, WebSources Sources, List<LoggedCall> ToolCalls);

public interface IWebBackend
{
    Task<List<SearchResult>> SearchAsync(string query, int count);
    Task<string> FetchAsync(string url);
}

public sealed class PageNotFoundException(string url) : Exception(url);

internal sealed record StoredPage(string Title, string Html);

public static partial class WebText
{
    private static readonly (string Entity, string Char)[] Entities =
        [("&nbsp;", " "), ("&lt;", "<"), ("&gt;", ">"), ("&quot;", "\""), ("&#39;", "'"), ("&amp;", "&")];

    /// <summary>Scripts, styles and comments removed; block ends become line breaks; tags removed; a few entities decoded.</summary>
    public static string HtmlToText(string html)
    {
        var text = Comment().Replace(ScriptStyle().Replace(html, " "), " ");
        text = Break().Replace(text, "\n");
        text = Tag().Replace(text, "");
        foreach (var (entity, c) in Entities) text = text.Replace(entity, c);
        return string.Join("\n", text.Split('\n').Select(l => Spaces().Replace(l, " ").Trim()).Where(l => l.Length > 0));
    }

    public static string PageTitle(string html)
    {
        var match = Title().Match(html);
        return match.Success ? HtmlToText(match.Groups[1].Value) : "";
    }

    public static string Normalize(string text) => Whitespace().Replace(text.Replace("*", "").Replace("`", ""), " ").Trim();

    [GeneratedRegex(@"<(script|style)\b[^>]*>[\s\S]*?</\1\s*>", RegexOptions.IgnoreCase)]
    private static partial Regex ScriptStyle();
    [GeneratedRegex(@"<!--[\s\S]*?-->")]
    private static partial Regex Comment();
    [GeneratedRegex(@"<br\s*/?>|</(p|div|h[1-6]|li|tr|title|article|section|main|nav|header|footer|ul|ol|table)\s*>", RegexOptions.IgnoreCase)]
    private static partial Regex Break();
    [GeneratedRegex("<[^>]*>")]
    private static partial Regex Tag();
    [GeneratedRegex(@"<title[^>]*>([\s\S]*?)</title\s*>", RegexOptions.IgnoreCase)]
    private static partial Regex Title();
    [GeneratedRegex("[ \t\r\f\v]+")]
    private static partial Regex Spaces();
    [GeneratedRegex(@"\s+")]
    private static partial Regex Whitespace();
}

internal static class Terms
{
    public static List<string> Of(HashSet<string> stopwords, string text) =>
        TextTools.Tokenize(text).Where(t => !stopwords.Contains(t)).ToList();
}

/// <summary>A fixed snapshot of a few pages (web/pages.json): deterministic tests and demos without network or keys.</summary>
public sealed class OfflineWeb : IWebBackend
{
    private readonly Dictionary<string, StoredPage> _pages = WebResearch.Recipe.ReadAsset<Dictionary<string, StoredPage>>("web/pages.json");
    private readonly List<string> _urls;
    private readonly Dictionary<string, string> _texts;
    private readonly HashSet<string> _stopwords;
    private readonly Bm25 _bm25;

    public OfflineWeb()
    {
        var config = HybridRetrieval.Recipe.Config<HybridConfig>();
        _urls = _pages.Keys.Order(StringComparer.Ordinal).ToList();
        _texts = _urls.ToDictionary(u => u, u => WebText.HtmlToText(_pages[u].Html));
        _stopwords = [.. config.Stopwords];
        _bm25 = new Bm25(_urls.Select(u => Terms.Of(_stopwords, _texts[u])).ToList(), config.Bm25.K1, config.Bm25.B);
    }

    public Task<List<SearchResult>> SearchAsync(string query, int count) => Task.FromResult(
        HybridRetrieval.Rank(_urls, _bm25.Scores(Terms.Of(_stopwords, query)), positiveOnly: true).Take(count)
            .Select(u => new SearchResult(_pages[u].Title, u, _texts[u].Length > 200 ? _texts[u][..200] : _texts[u])).ToList());

    public Task<string> FetchAsync(string url) =>
        _pages.TryGetValue(url, out var page) ? Task.FromResult(page.Html) : throw new PageNotFoundException(url);
}

/// <summary>Real HTTP fetches and Brave Search (BRAVE_API_KEY). Redirects are not followed; size and time are capped.</summary>
public sealed class LiveWeb(TimeSpan timeout, int maxBytes) : IWebBackend
{
    // A redirect could leave the allowlist, so it is not followed
    private readonly HttpClient _http = new(new HttpClientHandler { AllowAutoRedirect = false }) { Timeout = timeout };

    public async Task<List<SearchResult>> SearchAsync(string query, int count)
    {
        var key = Environment.GetEnvironmentVariable("BRAVE_API_KEY");
        if (string.IsNullOrEmpty(key)) throw new InvalidOperationException("web_search needs BRAVE_API_KEY (or WEB_BACKEND=offline)");
        using var request = new HttpRequestMessage(HttpMethod.Get,
            $"https://api.search.brave.com/res/v1/web/search?q={Uri.EscapeDataString(query)}&count={count}");
        request.Headers.Add("Accept", "application/json");
        request.Headers.Add("X-Subscription-Token", key);
        using var response = await _http.SendAsync(request);
        response.EnsureSuccessStatusCode();
        var data = JsonNode.Parse(await response.Content.ReadAsStringAsync());
        return (data?["web"]?["results"] as JsonArray ?? [])
            .Select(r => new SearchResult((string?)r?["title"] ?? "", (string?)r?["url"] ?? "", WebText.HtmlToText((string?)r?["description"] ?? "")))
            .ToList();
    }

    public async Task<string> FetchAsync(string url)
    {
        using var request = new HttpRequestMessage(HttpMethod.Get, url);
        request.Headers.Add("User-Agent", "polyglot-ai-cookbook/1.0");
        using var response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead);
        if (response.StatusCode == HttpStatusCode.NotFound) throw new PageNotFoundException(url);
        if (!response.IsSuccessStatusCode) throw new HttpRequestException($"HTTP {(int)response.StatusCode}");
        await using var stream = await response.Content.ReadAsStreamAsync();
        var buffer = new byte[maxBytes];
        var read = 0;
        int n;
        while (read < maxBytes && (n = await stream.ReadAsync(buffer.AsMemory(read, maxBytes - read))) > 0) read += n;
        return Encoding.UTF8.GetString(buffer, 0, read);
    }
}

/// <summary>The tools of one research run: handbook search, web search and fetch, and the citation check.</summary>
public sealed class Research
{
    private readonly IWebBackend _web;
    private readonly Dictionary<string, Chunk> _byId;
    private readonly HashSet<string> _stopwords;
    private readonly Bm25 _bm25;

    public WebResearchConfig Config { get; } = WebResearch.Recipe.Config<WebResearchConfig>();
    public List<string> Allowed { get; }
    public List<Chunk> Sections { get; }
    public Dictionary<string, string> Fetched { get; } = new();
    public List<string> FetchedOrder { get; } = [];
    public List<string> UsedSections { get; } = [];

    public Research(IWebBackend web)
    {
        _web = web;
        var env = Environment.GetEnvironmentVariable("WEB_ALLOWED_DOMAINS");
        Allowed = string.IsNullOrEmpty(env) ? Config.AllowedDomains : env.Split(',').Select(d => d.Trim().ToLowerInvariant()).ToList();
        var hc = HybridRetrieval.Recipe.Config<HybridConfig>();
        _stopwords = [.. hc.Stopwords];
        Sections = HybridRetrieval.ChunkMarkdown("handbook.md", File.ReadAllText(Path.Combine(WebResearch.Recipe.Root, "handbook.md")));
        _byId = Sections.ToDictionary(s => s.Id);
        _bm25 = new Bm25(Sections.Select(s => Terms.Of(_stopwords, s.Text)).ToList(), hc.Bm25.K1, hc.Bm25.B);
    }

    /// <summary>Egress control in code: https only, and the host must be an allowed domain or a subdomain of one.</summary>
    public string? CheckUrl(string url)
    {
        if (url.Length < 8 || !url[..8].Equals("https://", StringComparison.OrdinalIgnoreCase)) return "only https URLs are allowed";
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || string.IsNullOrEmpty(uri.Host)) return $"invalid url: {url}";
        var host = uri.Host.ToLowerInvariant();
        return Allowed.Any(d => host == d || host.EndsWith("." + d, StringComparison.Ordinal)) ? null : $"domain not allowed: {host}";
    }

    public JsonObject SearchHandbook(string query)
    {
        var top = HybridRetrieval.Rank(Sections.Select(s => s.Id).ToList(), _bm25.Scores(Terms.Of(_stopwords, query)), positiveOnly: true)
            .Take(Config.HandbookResults).ToList();
        foreach (var id in top.Where(id => !UsedSections.Contains(id))) UsedSections.Add(id);
        return new JsonObject
        {
            ["sections"] = new JsonArray(top.Select(id => (JsonNode)new JsonObject
            {
                ["id"] = id,
                ["title"] = _byId[id].Title,
                ["text"] = _byId[id].Body,
            }).ToArray()),
        };
    }

    public async Task<JsonObject> WebSearchAsync(string query)
    {
        List<SearchResult> results;
        try
        {
            results = await _web.SearchAsync(query, Config.SearchResults);
        }
        catch (Exception e)
        {
            return new JsonObject { ["error"] = $"web search failed: {e.Message}" };
        }
        var allowed = results.Where(r => CheckUrl(r.Url) is null).ToList();
        return new JsonObject
        {
            ["results"] = new JsonArray(allowed.Select(r => (JsonNode)new JsonObject
            {
                ["title"] = r.Title,
                ["url"] = r.Url,
                ["snippet"] = r.Snippet,
            }).ToArray()),
            ["filtered"] = results.Count - allowed.Count,
        };
    }

    public async Task<JsonObject> FetchPageAsync(string url)
    {
        if (CheckUrl(url) is { } problem) return new JsonObject { ["error"] = problem };
        string html;
        try
        {
            html = await _web.FetchAsync(url);
        }
        catch (PageNotFoundException)
        {
            return new JsonObject { ["error"] = $"page not found: {url}" };
        }
        catch (Exception e)
        {
            return new JsonObject { ["error"] = $"fetch failed: {e.Message}" };
        }
        var text = WebText.HtmlToText(html);
        var limit = Config.MaxPageChars;
        var shown = text.Length > limit ? text[..limit] : text;
        if (!Fetched.ContainsKey(url)) FetchedOrder.Add(url);
        Fetched[url] = shown;
        return new JsonObject
        {
            ["url"] = url,
            ["title"] = WebText.PageTitle(html),
            ["text"] = shown,
            ["truncated"] = text.Length > limit,
        };
    }

    public async Task<(JsonObject, string)> ExecuteAsync(string name, JsonElement args)
    {
        string Arg(string key) => args.TryGetProperty(key, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString()! : "";
        JsonObject result;
        switch (name)
        {
            case "search_handbook": result = SearchHandbook(Arg("query")); break;
            case "web_search": result = await WebSearchAsync(Arg("query")); break;
            case "fetch_page": result = await FetchPageAsync(Arg("url")); break;
            default: return (new JsonObject { ["error"] = $"unknown tool: {name}" }, "blocked");
        }
        return (result, result.ContainsKey("error") ? "blocked" : "executed");
    }

    /// <summary>Grounding check: handbook quotes against the section, web quotes against a page fetched in this run.</summary>
    public List<string> Verify(JsonElement answer)
    {
        var problems = new List<string>();
        if (!answer.TryGetProperty("citations", out var citations) || citations.ValueKind != JsonValueKind.Array) return problems;
        var i = 0;
        foreach (var c in citations.EnumerateArray())
        {
            var quote = WebText.Normalize(c.GetProperty("quote").GetString() ?? "");
            var reference = c.GetProperty("ref").GetString() ?? "";
            if (quote.Length == 0) problems.Add($"citation {i}: empty quote");
            else if (c.GetProperty("source").GetString() == "handbook")
            {
                if (!_byId.TryGetValue(reference, out var section)) problems.Add($"citation {i}: unknown handbook section {reference}");
                else if (!WebText.Normalize(section.Text).Contains(quote, StringComparison.Ordinal))
                    problems.Add($"citation {i}: quote not found in section {reference}");
            }
            else if (!Fetched.TryGetValue(reference, out var page)) problems.Add($"citation {i}: page {reference} was not fetched in this run");
            else if (!WebText.Normalize(page).Contains(quote, StringComparison.Ordinal)) problems.Add($"citation {i}: quote not found on page {reference}");
            i++;
        }
        return problems;
    }
}

public static class WebResearch
{
    internal static readonly Recipe Recipe = new("context/web-research");

    /// <summary>WEB_BACKEND: offline (default; the snapshot in web/pages.json) or live (HTTP + Brave Search).</summary>
    public static IWebBackend CreateWeb()
    {
        var config = Recipe.Config<WebResearchConfig>();
        return string.Equals(Environment.GetEnvironmentVariable("WEB_BACKEND"), "live", StringComparison.OrdinalIgnoreCase)
            ? new LiveWeb(TimeSpan.FromSeconds(config.FetchTimeoutSeconds), config.MaxFetchBytes)
            : new OfflineWeb();
    }

    public static async Task<WebResearchResult> RunAsync(ILlmClient llm, WebResearchInput input, CancellationToken ct = default)
    {
        var research = new Research(CreateWeb());
        var outcome = await Runtime.RunLoopAsync(
            llm, Recipe.Prompt("system"), input.Question, Recipe.ReadAsset<List<ToolDefinition>>("tools.json"), research.ExecuteAsync,
            research.Config.MaxSteps, "submit_answer", research.Verify, Recipe.Prompt("reminder"), ct);
        var citations = outcome.Final is { } f && f.TryGetProperty("citations", out var c) ? c : JsonSerializer.SerializeToElement(Array.Empty<object>());
        var answer = outcome.Final is { } g && g.TryGetProperty("answer", out var a) ? a.GetString() : null;
        return new WebResearchResult(outcome.Status, answer, citations, citations.GetArrayLength() > 0, outcome.Steps,
            new WebSources(research.UsedSections, research.FetchedOrder), outcome.ToolCalls);
    }
}
