// Hybrid retrieval: BM25 + dense embeddings, fused with RRF, optionally reranked by an LLM.
// Spec: recipes/knowledge/hybrid-retrieval
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Cookbook.Knowledge;

public sealed record HybridInput(string Query, bool? Rerank = null);
public sealed record Bm25Config(double K1, double B);
public sealed record HybridConfig(
    string CorpusDir, Bm25Config Bm25, int RrfK, int CandidateK, int TopK, int RerankCandidates, int RerankMaxChars,
    List<string> Stopwords);
public sealed record Chunk(string Id, string Title, string Body)
{
    public string Text => $"{Title}\n{Body}";
}
public sealed record Rankings(List<string> Bm25, List<string> Dense, List<string> Hybrid, List<string>? Reranked);
public sealed record HybridHit(string Id, string Title, string Text);
public sealed record HybridResult(string Query, Rankings Rankings, List<HybridHit> Results);

internal sealed record RerankScore(string Id, int Relevance);
internal sealed record RerankAnswer(List<RerankScore>? Scores);

public static partial class HybridRetrieval
{
    internal static readonly Recipe Recipe = new("knowledge/hybrid-retrieval");

    public static string Slugify(string heading)
    {
        var slug = NonAlphanumeric().Replace(heading.ToLowerInvariant(), "-").Trim('-');
        return slug.Length > 0 ? slug : "section";
    }

    /// <summary>Structure-aware chunking: one chunk per heading section; the title is the heading path (contextual header).</summary>
    public static List<Chunk> ChunkMarkdown(string file, string content)
    {
        var chunks = new List<Chunk>();
        var stack = new List<(int Level, string Heading)>();
        var body = new List<string>();
        var slug = "preamble";
        var seen = new Dictionary<string, int>();
        var inFence = false;

        void Flush()
        {
            var text = string.Join("\n", body).Trim();
            if (text.Length == 0) return;
            seen[slug] = seen.GetValueOrDefault(slug) + 1;
            var unique = seen[slug] == 1 ? slug : $"{slug}-{seen[slug]}";
            chunks.Add(new Chunk($"{file}#{unique}", string.Join(" > ", stack.Select(s => s.Heading)), text));
        }

        foreach (var line in content.Replace("\r\n", "\n").Split('\n'))
        {
            if (line.StartsWith("```", StringComparison.Ordinal)) inFence = !inFence;
            var match = inFence ? null : Heading().Match(line);
            if (match is { Success: true })
            {
                Flush();
                var level = match.Groups[1].Value.Length;
                var heading = match.Groups[2].Value.Trim();
                stack = [.. stack.Where(s => s.Level < level), (level, heading)];
                slug = Slugify(heading);
                body = [];
            }
            else
            {
                body.Add(line);
            }
        }
        Flush();
        return chunks;
    }

    public static List<Chunk> LoadChunks(string? root = null)
    {
        var folder = root ?? Path.GetFullPath(Path.Combine(Recipe.Root, Recipe.Config<HybridConfig>().CorpusDir));
        return Directory.EnumerateFiles(folder, "*.md")
            .Select(Path.GetFileName).OfType<string>()
            .Order(StringComparer.Ordinal)
            .SelectMany(name => ChunkMarkdown(name, File.ReadAllText(Path.Combine(folder, name))))
            .ToList();
    }

    public static double Cosine(double[] a, double[] b)
    {
        double dot = 0, na = 0, nb = 0;
        for (var i = 0; i < Math.Min(a.Length, b.Length); i++) dot += a[i] * b[i];
        foreach (var x in a) na += x * x;
        foreach (var y in b) nb += y * y;
        return na > 0 && nb > 0 ? dot / (Math.Sqrt(na) * Math.Sqrt(nb)) : 0;
    }

    /// <summary>Sort by score (descending), ties by id (ordinal).</summary>
    public static List<string> Rank(IReadOnlyList<string> ids, IReadOnlyList<double> scores, bool positiveOnly = false) =>
        ids.Select((id, i) => (Id: id, Score: scores[i]))
            .Where(p => !positiveOnly || p.Score > 0)
            .OrderByDescending(p => p.Score).ThenBy(p => p.Id, StringComparer.Ordinal)
            .Select(p => p.Id).ToList();

    /// <summary>Reciprocal Rank Fusion: score(d) = sum over rankings of 1 / (k + rank), rank starting at 1.</summary>
    public static List<string> Rrf(IEnumerable<IReadOnlyList<string>> rankings, int k)
    {
        var scores = new Dictionary<string, double>();
        foreach (var ranking in rankings)
            for (var i = 0; i < ranking.Count; i++)
                scores[ranking[i]] = scores.GetValueOrDefault(ranking[i]) + 1.0 / (k + i + 1);
        return scores.OrderByDescending(p => p.Value).ThenBy(p => p.Key, StringComparer.Ordinal).Select(p => p.Key).ToList();
    }

    public static async Task<HybridResult> RunAsync(ILlmClient llm, HybridInput input, CancellationToken ct = default)
    {
        var index = await HybridIndex.BuildAsync(llm, ct: ct);
        var rerank = input.Rerank ?? true;
        var rankings = await index.RankingsAsync(input.Query, rerank, ct);
        var topK = index.Config.TopK;
        var final = (rerank ? rankings.Reranked : rankings.Hybrid) ?? [];
        Console.Error.WriteLine($"hybrid retrieval: {string.Join(", ", rankings.Hybrid.Take(3))}");
        return new HybridResult(
            input.Query,
            new Rankings(
                [.. rankings.Bm25.Take(topK)], [.. rankings.Dense.Take(topK)], [.. rankings.Hybrid.Take(topK)],
                rankings.Reranked is null ? null : [.. rankings.Reranked.Take(topK)]),
            final.Take(topK).Select(id => new HybridHit(id, index.ById[id].Title, index.ById[id].Body)).ToList());
    }

    [GeneratedRegex("[^a-z0-9]+")]
    private static partial Regex NonAlphanumeric();

    [GeneratedRegex(@"^(#{1,6})\s+(.*)$")]
    private static partial Regex Heading();
}

/// <summary>Okapi BM25 with idf = ln(1 + (N - df + 0.5) / (df + 0.5)). Query terms count once.</summary>
public sealed class Bm25
{
    private readonly double _k1, _b, _avgdl;
    private readonly List<Dictionary<string, int>> _tf;
    private readonly List<int> _lengths;
    private readonly Dictionary<string, double> _idf = new();

    public Bm25(IReadOnlyList<List<string>> docs, double k1, double b)
    {
        _k1 = k1;
        _b = b;
        _tf = docs.Select(d => d.GroupBy(t => t).ToDictionary(g => g.Key, g => g.Count())).ToList();
        _lengths = docs.Select(d => d.Count).ToList();
        _avgdl = docs.Count > 0 ? _lengths.Sum() / (double)docs.Count : 0;
        var df = new Dictionary<string, int>();
        foreach (var counts in _tf)
            foreach (var term in counts.Keys)
                df[term] = df.GetValueOrDefault(term) + 1;
        foreach (var (term, d) in df) _idf[term] = Math.Log(1 + (docs.Count - d + 0.5) / (d + 0.5));
    }

    public List<double> Scores(IEnumerable<string> query)
    {
        var terms = query.Distinct().ToList(); // Distinct keeps first-occurrence order
        return _tf.Select((counts, i) =>
        {
            var score = 0.0;
            foreach (var term in terms)
            {
                if (!counts.TryGetValue(term, out var tf)) continue;
                var norm = tf + _k1 * (1 - _b + _b * _lengths[i] / _avgdl);
                score += _idf[term] * tf * (_k1 + 1) / norm;
            }
            return score;
        }).ToList();
    }
}

/// <summary>BM25 statistics and corpus embeddings, built once and queried many times.</summary>
public sealed class HybridIndex
{
    private readonly ILlmClient _llm;
    private readonly List<string> _ids;
    private readonly HashSet<string> _stopwords;
    private readonly Bm25 _bm25;
    private readonly IReadOnlyList<double[]> _vectors;

    public HybridConfig Config { get; }
    public IReadOnlyDictionary<string, Chunk> ById { get; }

    private HybridIndex(ILlmClient llm, HybridConfig config, List<Chunk> chunks, IReadOnlyList<double[]> vectors)
    {
        _llm = llm;
        Config = config;
        _vectors = vectors;
        ById = chunks.ToDictionary(c => c.Id);
        _ids = chunks.Select(c => c.Id).ToList();
        _stopwords = [.. config.Stopwords];
        _bm25 = new Bm25(chunks.Select(c => Terms(c.Text)).ToList(), config.Bm25.K1, config.Bm25.B);
    }

    public static async Task<HybridIndex> BuildAsync(ILlmClient llm, List<Chunk>? chunks = null, CancellationToken ct = default)
    {
        chunks ??= HybridRetrieval.LoadChunks();
        var vectors = await llm.EmbedAsync(chunks.Select(c => c.Text).ToList(), ct);
        return new HybridIndex(llm, HybridRetrieval.Recipe.Config<HybridConfig>(), chunks, vectors);
    }

    private List<string> Terms(string text) => TextTools.Tokenize(text).Where(t => !_stopwords.Contains(t)).ToList();

    public async Task<Rankings> RankingsAsync(string query, bool rerank, CancellationToken ct = default)
    {
        var bm25 = HybridRetrieval.Rank(_ids, _bm25.Scores(Terms(query)), positiveOnly: true).Take(Config.CandidateK).ToList();
        var queryVector = (await _llm.EmbedAsync([query], ct))[0];
        var dense = HybridRetrieval.Rank(_ids, _vectors.Select(v => HybridRetrieval.Cosine(queryVector, v)).ToList())
            .Take(Config.CandidateK).ToList();
        var hybrid = HybridRetrieval.Rrf([bm25, dense], Config.RrfK);
        var reranked = rerank ? await RerankAsync(query, hybrid.Take(Config.RerankCandidates).ToList(), ct) : null;
        return new Rankings(bm25, dense, hybrid, reranked);
    }

    /// <summary>LLM as a listwise reranker: scores 0-3, ties keep the hybrid order; missing ids go last.</summary>
    public async Task<List<string>> RerankAsync(string query, List<string> candidates, CancellationToken ct = default)
    {
        if (candidates.Count == 0) return [];
        var limit = Config.RerankMaxChars;
        var blocks = candidates.Select(id =>
        {
            var chunk = ById[id];
            var body = chunk.Body.Length > limit ? chunk.Body[..limit] : chunk.Body;
            return $"[{id}] {chunk.Title}\n{body}";
        });
        var recipe = HybridRetrieval.Recipe;
        var answer = await _llm.AskAsync<RerankAnswer>(
            recipe,
            recipe.Prompt("rerank_system"),
            recipe.Prompt("rerank_user", new Dictionary<string, object> { ["query"] = query, ["candidates"] = string.Join("\n\n", blocks) }),
            "rerank", ct);
        var relevance = new Dictionary<string, int>();
        foreach (var item in answer.Scores ?? [])
            if (candidates.Contains(item.Id)) relevance.TryAdd(item.Id, item.Relevance);
        return candidates
            .Select((id, position) => (Id: id, Position: position))
            .OrderByDescending(c => relevance.GetValueOrDefault(c.Id, -1)).ThenBy(c => c.Position)
            .Select(c => c.Id).ToList();
    }
}
