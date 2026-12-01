package cookbook.knowledge;

import com.fasterxml.jackson.databind.JsonNode;

import cookbook.LlmClient;
import cookbook.Recipe;
import cookbook.TextTools;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Hybrid retrieval: BM25 + dense embeddings, fused with RRF, optionally reranked by an LLM. Spec:
 * recipes/knowledge/hybrid-retrieval
 */
public final class HybridRetrieval {
    private static final Logger LOG = Logger.getLogger(HybridRetrieval.class.getName());
    public static final Recipe RECIPE = new Recipe("knowledge/hybrid-retrieval");
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.*)$");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");

    private HybridRetrieval() {}

    public record Input(String query, Boolean rerank) {}

    public record Bm25Config(double k1, double b) {}

    public record Config(
            String corpusDir,
            Bm25Config bm25,
            int rrfK,
            int candidateK,
            int topK,
            int rerankCandidates,
            int rerankMaxChars,
            List<String> stopwords) {}

    public record Chunk(String id, String title, String body) {
        public String text() {
            return title + "\n" + body;
        }
    }

    public record Rankings(
            List<String> bm25, List<String> dense, List<String> hybrid, List<String> reranked) {}

    public record Hit(String id, String title, String text) {}

    public record Result(String query, Rankings rankings, List<Hit> results) {}

    public static String slugify(String heading) {
        String slug =
                NON_ALNUM
                        .matcher(heading.toLowerCase(Locale.ROOT))
                        .replaceAll("-")
                        .replaceAll("^-+|-+$", "");
        return slug.isEmpty() ? "section" : slug;
    }

    private record Level(int level, String heading) {}

    /**
     * Structure-aware chunking: one chunk per heading section; the title is the heading path
     * (contextual header).
     */
    public static List<Chunk> chunkMarkdown(String file, String content) {
        List<Chunk> chunks = new ArrayList<>();
        List<Level> stack = new ArrayList<>();
        List<String> body = new ArrayList<>();
        String slug = "preamble";
        Map<String, Integer> seen = new HashMap<>();
        boolean inFence = false;

        for (String line : content.replace("\r\n", "\n").split("\n", -1)) {
            if (line.startsWith("```")) inFence = !inFence;
            Matcher match = inFence ? null : HEADING.matcher(line);
            if (match != null && match.matches()) {
                flush(chunks, file, slug, stack, body, seen);
                int level = match.group(1).length();
                String heading = match.group(2).strip();
                stack.removeIf(s -> s.level() >= level);
                stack.add(new Level(level, heading));
                slug = slugify(heading);
                body = new ArrayList<>();
            } else {
                body.add(line);
            }
        }
        flush(chunks, file, slug, stack, body, seen);
        return chunks;
    }

    private static void flush(
            List<Chunk> chunks,
            String file,
            String slug,
            List<Level> stack,
            List<String> body,
            Map<String, Integer> seen) {
        String text = String.join("\n", body).strip();
        if (text.isEmpty()) return;
        int count = seen.merge(slug, 1, Integer::sum);
        String unique = count == 1 ? slug : slug + "-" + count;
        String title = String.join(" > ", stack.stream().map(Level::heading).toList());
        chunks.add(new Chunk(file + "#" + unique, title, text));
    }

    public static List<Chunk> loadChunks() {
        Path folder = RECIPE.root().resolve(RECIPE.config(Config.class).corpusDir()).normalize();
        try (Stream<Path> files = Files.list(folder)) {
            List<String> names =
                    files.map(p -> p.getFileName().toString())
                            .filter(n -> n.endsWith(".md"))
                            .sorted()
                            .toList();
            List<Chunk> chunks = new ArrayList<>();
            for (String name : names)
                chunks.addAll(
                        chunkMarkdown(
                                name,
                                Files.readString(folder.resolve(name), StandardCharsets.UTF_8)));
            return chunks;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static double cosine(double[] a, double[] b) {
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) dot += a[i] * b[i];
        for (double x : a) na += x * x;
        for (double y : b) nb += y * y;
        return na > 0 && nb > 0 ? dot / (Math.sqrt(na) * Math.sqrt(nb)) : 0;
    }

    private record Scored(String id, double score) {}

    /** Sort by score (descending), ties by id (ordinal). */
    public static List<String> rank(List<String> ids, List<Double> scores, boolean positiveOnly) {
        return IntStream.range(0, ids.size())
                .mapToObj(i -> new Scored(ids.get(i), scores.get(i)))
                .filter(s -> !positiveOnly || s.score() > 0)
                .sorted(
                        Comparator.comparingDouble(Scored::score)
                                .reversed()
                                .thenComparing(Scored::id))
                .map(Scored::id)
                .toList();
    }

    /**
     * Reciprocal Rank Fusion: score(d) = sum over rankings of 1 / (k + rank), rank starting at 1.
     */
    public static List<String> rrf(List<List<String>> rankings, int k) {
        Map<String, Double> scores = new LinkedHashMap<>();
        for (List<String> ranking : rankings) {
            for (int i = 0; i < ranking.size(); i++)
                scores.merge(ranking.get(i), 1.0 / (k + i + 1), Double::sum);
        }
        return scores.entrySet().stream()
                .map(e -> new Scored(e.getKey(), e.getValue()))
                .sorted(
                        Comparator.comparingDouble(Scored::score)
                                .reversed()
                                .thenComparing(Scored::id))
                .map(Scored::id)
                .toList();
    }

    /** Okapi BM25 with idf = ln(1 + (N - df + 0.5) / (df + 0.5)). Query terms count once. */
    public static final class Bm25 {
        private final double k1;
        private final double b;
        private final double avgdl;
        private final List<Map<String, Integer>> tf = new ArrayList<>();
        private final List<Integer> lengths = new ArrayList<>();
        private final Map<String, Double> idf = new HashMap<>();

        public Bm25(List<List<String>> docs, double k1, double b) {
            this.k1 = k1;
            this.b = b;
            Map<String, Integer> df = new HashMap<>();
            for (List<String> doc : docs) {
                Map<String, Integer> counts = new HashMap<>();
                for (String t : doc) counts.merge(t, 1, Integer::sum);
                tf.add(counts);
                lengths.add(doc.size());
                for (String term : counts.keySet()) df.merge(term, 1, Integer::sum);
            }
            this.avgdl =
                    docs.isEmpty()
                            ? 0
                            : lengths.stream().mapToInt(Integer::intValue).sum()
                                    / (double) docs.size();
            int n = docs.size();
            df.forEach((term, d) -> idf.put(term, Math.log(1 + (n - d + 0.5) / (d + 0.5))));
        }

        public List<Double> scores(List<String> query) {
            List<String> terms = new ArrayList<>(new LinkedHashSet<>(query));
            List<Double> result = new ArrayList<>();
            for (int i = 0; i < tf.size(); i++) {
                double score = 0;
                for (String term : terms) {
                    Integer count = tf.get(i).get(term);
                    if (count == null) continue;
                    double norm = count + k1 * (1 - b + b * lengths.get(i) / avgdl);
                    score += idf.get(term) * count * (k1 + 1) / norm;
                }
                result.add(score);
            }
            return result;
        }
    }

    /** BM25 statistics and corpus embeddings, built once and queried many times. */
    public static final class Index {
        public final Config config;
        public final Map<String, Chunk> byId = new LinkedHashMap<>();
        private final LlmClient llm;
        private final List<String> ids;
        private final Set<String> stopwords;
        private final Bm25 bm25;
        private final List<double[]> vectors;

        public Index(LlmClient llm) {
            this(llm, loadChunks());
        }

        public Index(LlmClient llm, List<Chunk> chunks) {
            this.llm = llm;
            this.config = RECIPE.config(Config.class);
            chunks.forEach(c -> byId.put(c.id(), c));
            this.ids = chunks.stream().map(Chunk::id).toList();
            this.stopwords = new HashSet<>(config.stopwords());
            this.bm25 =
                    new Bm25(
                            chunks.stream().map(c -> terms(c.text())).toList(),
                            config.bm25().k1(),
                            config.bm25().b());
            this.vectors = llm.embed(chunks.stream().map(Chunk::text).toList());
        }

        private List<String> terms(String text) {
            return TextTools.tokenize(text).stream().filter(t -> !stopwords.contains(t)).toList();
        }

        public Rankings rankings(String query, boolean rerank) {
            List<String> bm25Ranking =
                    head(rank(ids, bm25.scores(terms(query)), true), config.candidateK());
            double[] queryVector = llm.embed(List.of(query)).get(0);
            List<Double> similarities = vectors.stream().map(v -> cosine(queryVector, v)).toList();
            List<String> dense = head(rank(ids, similarities, false), config.candidateK());
            List<String> hybrid = rrf(List.of(bm25Ranking, dense), config.rrfK());
            List<String> reranked =
                    rerank ? rerank(query, head(hybrid, config.rerankCandidates())) : null;
            return new Rankings(bm25Ranking, dense, hybrid, reranked);
        }

        /**
         * LLM as a listwise reranker: scores 0-3, ties keep the hybrid order; missing ids go last.
         */
        public List<String> rerank(String query, List<String> candidates) {
            if (candidates.isEmpty()) return List.of();
            int limit = config.rerankMaxChars();
            List<String> blocks =
                    candidates.stream()
                            .map(
                                    id -> {
                                        Chunk chunk = byId.get(id);
                                        String body =
                                                chunk.body().length() > limit
                                                        ? chunk.body().substring(0, limit)
                                                        : chunk.body();
                                        return "[" + id + "] " + chunk.title() + "\n" + body;
                                    })
                            .toList();
            JsonNode answer =
                    llm.completeJson(
                            RECIPE.prompt("rerank_system"),
                            RECIPE.prompt(
                                    "rerank_user",
                                    Map.of(
                                            "query",
                                            query,
                                            "candidates",
                                            String.join("\n\n", blocks))),
                            "rerank",
                            RECIPE.schema("rerank"));
            Map<String, Integer> relevance = new HashMap<>();
            for (JsonNode item : answer.path("scores")) {
                String id = item.path("id").asText();
                if (candidates.contains(id))
                    relevance.putIfAbsent(id, item.path("relevance").asInt());
            }
            return IntStream.range(0, candidates.size())
                    .boxed()
                    .sorted(
                            Comparator.<Integer>comparingInt(
                                            i -> -relevance.getOrDefault(candidates.get(i), -1))
                                    .thenComparingInt(i -> i))
                    .map(candidates::get)
                    .toList();
        }
    }

    static List<String> head(List<String> list, int n) {
        return list.subList(0, Math.min(n, list.size()));
    }

    public static Result run(LlmClient llm, Input input) {
        Index index = new Index(llm);
        boolean rerank = input.rerank() == null || input.rerank();
        Rankings rankings = index.rankings(input.query(), rerank);
        int topK = index.config.topK();
        List<String> finalRanking = rerank ? rankings.reranked() : rankings.hybrid();
        LOG.info(() -> "hybrid retrieval: " + head(rankings.hybrid(), 3));
        List<Hit> hits =
                head(finalRanking, topK).stream()
                        .map(
                                id ->
                                        new Hit(
                                                id,
                                                index.byId.get(id).title(),
                                                index.byId.get(id).body()))
                        .toList();
        return new Result(
                input.query(),
                new Rankings(
                        head(rankings.bm25(), topK),
                        head(rankings.dense(), topK),
                        head(rankings.hybrid(), topK),
                        rankings.reranked() == null ? null : head(rankings.reranked(), topK)),
                hits);
    }
}
