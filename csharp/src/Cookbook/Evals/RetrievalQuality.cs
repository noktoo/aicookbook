// Eval · Retrieval quality: Recall@k, MRR@k and NDCG@k for every stage of the hybrid retriever.
// Spec: recipes/evals/retrieval-quality
using Cookbook.Knowledge;

namespace Cookbook.Evals;

public sealed record RetrievalQualityInput(bool? Rerank = null, int? Limit = null);
public sealed record StageMetrics(double Recall, double Mrr, double Ndcg);
public sealed record QueryScore(string Id, string Kind, Dictionary<string, double> Ndcg);
public sealed record RetrievalQualityResult(int Queries, int K, Dictionary<string, StageMetrics> Stages, List<QueryScore> PerQuery);

internal sealed record GoldenQuery(string Id, string Query, string Kind, List<string> Relevant);
internal sealed record GoldenSet(string Description, List<GoldenQuery> Queries);
internal sealed record RetrievalQualityConfig(string TargetRecipe, int K, List<string> Stages);

public static class RetrievalQuality
{
    private static readonly Recipe Recipe = new("evals/retrieval-quality");

    public static double Recall(IReadOnlyList<string> ranking, ISet<string> relevant, int k) =>
        ranking.Take(k).Count(relevant.Contains) / (double)relevant.Count;

    public static double Mrr(IReadOnlyList<string> ranking, ISet<string> relevant, int k)
    {
        var top = ranking.Take(k).ToList();
        var position = top.FindIndex(relevant.Contains);
        return position < 0 ? 0 : 1.0 / (position + 1);
    }

    /// <summary>Binary relevance: DCG = sum rel_i / log2(i + 1), normalised by the ideal ranking.</summary>
    public static double Ndcg(IReadOnlyList<string> ranking, ISet<string> relevant, int k)
    {
        var dcg = ranking.Take(k).Select((doc, i) => relevant.Contains(doc) ? 1.0 / Math.Log2(i + 2) : 0).Sum();
        var ideal = Enumerable.Range(1, Math.Min(relevant.Count, k)).Sum(position => 1.0 / Math.Log2(position + 1));
        return dcg / ideal;
    }

    private static List<string>? Stage(Rankings r, string stage) => stage switch
    {
        "bm25" => r.Bm25,
        "dense" => r.Dense,
        "hybrid" => r.Hybrid,
        "reranked" => r.Reranked,
        _ => throw new ArgumentException($"unknown stage {stage}"),
    };

    public static async Task<RetrievalQualityResult> RunAsync(ILlmClient llm, RetrievalQualityInput input, CancellationToken ct = default)
    {
        var config = Recipe.Config<RetrievalQualityConfig>();
        var k = config.K;
        var rerank = input.Rerank ?? true;
        var queries = Recipe.ReadAsset<GoldenSet>("golden-set.json").Queries;
        if (input.Limit is > 0) queries = queries.Take(input.Limit.Value).ToList();
        var stages = config.Stages.Where(s => rerank || s != "reranked").ToList();

        var index = await HybridIndex.BuildAsync(llm, ct: ct); // embeds the corpus once for all queries
        var totals = stages.ToDictionary(s => s, _ => new double[3]);
        var perQuery = new List<QueryScore>();
        foreach (var q in queries)
        {
            var relevant = q.Relevant.ToHashSet();
            var rankings = await index.RankingsAsync(q.Query, rerank, ct);
            var row = new QueryScore(q.Id, q.Kind, new Dictionary<string, double>());
            foreach (var stage in stages)
            {
                var ranking = Stage(rankings, stage) ?? [];
                totals[stage][0] += Recall(ranking, relevant, k);
                totals[stage][1] += Mrr(ranking, relevant, k);
                var value = Ndcg(ranking, relevant, k);
                totals[stage][2] += value;
                row.Ndcg[stage] = TextTools.Round4(value);
            }
            perQuery.Add(row);
        }

        var n = queries.Count;
        double Mean(double total) => n > 0 ? TextTools.Round4(total / n) : 0;
        var summary = stages.ToDictionary(s => s, s => new StageMetrics(Mean(totals[s][0]), Mean(totals[s][1]), Mean(totals[s][2])));
        return new RetrievalQualityResult(n, k, summary, perQuery);
    }
}
