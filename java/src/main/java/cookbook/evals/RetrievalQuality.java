package cookbook.evals;

import com.fasterxml.jackson.databind.JsonNode;

import cookbook.LlmClient;
import cookbook.Recipe;
import cookbook.TextTools;
import cookbook.knowledge.HybridRetrieval;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Eval · Retrieval quality: Recall@k, MRR@k and NDCG@k for every stage of the hybrid retriever.
 * Spec: recipes/evals/retrieval-quality
 */
public final class RetrievalQuality {
    private static final Recipe RECIPE = new Recipe("evals/retrieval-quality");

    private RetrievalQuality() {}

    public record Input(Boolean rerank, Integer limit) {}

    public record Metrics(double recall, double mrr, double ndcg) {}

    public record QueryScore(String id, String kind, Map<String, Double> ndcg) {}

    public record Result(
            int queries, int k, Map<String, Metrics> stages, List<QueryScore> perQuery) {}

    record Config(String targetRecipe, int k, List<String> stages) {}

    public static double recall(List<String> ranking, Set<String> relevant, int k) {
        return ranking.stream().limit(k).filter(relevant::contains).count()
                / (double) relevant.size();
    }

    public static double mrr(List<String> ranking, Set<String> relevant, int k) {
        for (int i = 0; i < Math.min(k, ranking.size()); i++) {
            if (relevant.contains(ranking.get(i))) return 1.0 / (i + 1);
        }
        return 0;
    }

    private static double log2(double x) {
        return Math.log(x) / Math.log(2);
    }

    /** Binary relevance: DCG = sum rel_i / log2(i + 1), normalised by the ideal ranking. */
    public static double ndcg(List<String> ranking, Set<String> relevant, int k) {
        double dcg = 0;
        for (int i = 0; i < Math.min(k, ranking.size()); i++) {
            if (relevant.contains(ranking.get(i))) dcg += 1.0 / log2(i + 2);
        }
        double ideal = 0;
        for (int position = 1; position <= Math.min(relevant.size(), k); position++)
            ideal += 1.0 / log2(position + 1);
        return dcg / ideal;
    }

    private static List<String> stage(HybridRetrieval.Rankings r, String stage) {
        return switch (stage) {
            case "bm25" -> r.bm25();
            case "dense" -> r.dense();
            case "hybrid" -> r.hybrid();
            case "reranked" -> r.reranked();
            default -> throw new IllegalArgumentException("unknown stage " + stage);
        };
    }

    public static Result run(LlmClient llm, Input input) {
        Config config = RECIPE.config(Config.class);
        int k = config.k();
        boolean rerank = input.rerank() == null || input.rerank();
        List<JsonNode> queries = new ArrayList<>();
        RECIPE.readAsset("golden-set.json").path("queries").forEach(queries::add);
        if (input.limit() != null && input.limit() > 0)
            queries = queries.subList(0, Math.min(input.limit(), queries.size()));
        List<String> stages =
                config.stages().stream().filter(s -> rerank || !s.equals("reranked")).toList();

        HybridRetrieval.Index index =
                new HybridRetrieval.Index(llm); // embeds the corpus once for all queries
        Map<String, double[]> totals = new LinkedHashMap<>();
        stages.forEach(s -> totals.put(s, new double[3]));
        List<QueryScore> perQuery = new ArrayList<>();
        for (JsonNode q : queries) {
            Set<String> relevant = new HashSet<>();
            q.path("relevant").forEach(r -> relevant.add(r.asText()));
            HybridRetrieval.Rankings rankings = index.rankings(q.path("query").asText(), rerank);
            Map<String, Double> row = new LinkedHashMap<>();
            for (String s : stages) {
                List<String> ranking = stage(rankings, s) == null ? List.of() : stage(rankings, s);
                totals.get(s)[0] += recall(ranking, relevant, k);
                totals.get(s)[1] += mrr(ranking, relevant, k);
                double value = ndcg(ranking, relevant, k);
                totals.get(s)[2] += value;
                row.put(s, TextTools.round4(value));
            }
            perQuery.add(new QueryScore(q.path("id").asText(), q.path("kind").asText(), row));
        }

        int n = queries.size();
        Map<String, Metrics> summary = new LinkedHashMap<>();
        totals.forEach(
                (s, t) ->
                        summary.put(
                                s,
                                new Metrics(
                                        n > 0 ? TextTools.round4(t[0] / n) : 0,
                                        n > 0 ? TextTools.round4(t[1] / n) : 0,
                                        n > 0 ? TextTools.round4(t[2] / n) : 0)));
        return new Result(n, k, summary, perQuery);
    }
}
