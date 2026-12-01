package cookbook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;

import cookbook.evals.RetrievalQuality;
import cookbook.knowledge.HybridRetrieval;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Chunking, fusion, text helpers and metrics against the shared fixtures and hand-computed values.
 */
class HybridRetrievalTest {

    @Test
    void producesTheSharedChunkIdsAndTitles() {
        JsonNode expected =
                new Recipe("knowledge/hybrid-retrieval").readAsset("fixtures/chunks.json");
        List<Map<String, String>> actual =
                HybridRetrieval.loadChunks().stream()
                        .map(c -> Map.of("id", c.id(), "title", c.title()))
                        .toList();
        assertEquals(expected, Recipe.JSON.valueToTree(actual));
    }

    @Test
    void skipsCodeFencesAndNumbersDuplicateSlugs() {
        List<HybridRetrieval.Chunk> chunks =
                HybridRetrieval.chunkMarkdown(
                        "f.md",
                        "# T\nintro\n```\n# not a heading\n```\n## A\none\n## A\ntwo\n### Empty\n");
        assertEquals(
                List.of("f.md#t", "f.md#a", "f.md#a-2"),
                chunks.stream().map(HybridRetrieval.Chunk::id).toList());
        assertEquals(
                List.of("T", "T > A", "T > A"),
                chunks.stream().map(HybridRetrieval.Chunk::title).toList());
    }

    @Test
    void sharesTheTextHelpers() {
        assertEquals(
                List.of("hello", "world", "v2", "0", "rger"),
                TextTools.tokenize("Hello, World! v2.0 — ÄRGER"));
        assertEquals(0x5CD3477EL, TextTools.fnv1a32("deploy"));
        assertEquals(0x811C9DC5L, TextTools.fnv1a32(""));
        assertEquals(0.1235, TextTools.round4(0.12345));
        assertEquals(0.6667, TextTools.round4(2.0 / 3));
    }

    @Test
    void hashEmbedderIsNormalisedAndDeterministic() {
        List<double[]> v =
                new HashEmbedder().embed(List.of("nightly deploy", "nightly deploy", "!!!"));
        assertTrue(java.util.Arrays.equals(v.get(0), v.get(1)));
        assertEquals(256, v.get(0).length);
        assertEquals(1.0, java.util.Arrays.stream(v.get(0)).map(x -> x * x).sum(), 1e-12);
        assertTrue(java.util.Arrays.stream(v.get(2)).allMatch(x -> x == 0));
    }

    @Test
    void fusesRanksNotScores() {
        assertEquals(
                List.of("a", "c", "b"),
                HybridRetrieval.rrf(List.of(List.of("a", "b", "c"), List.of("c", "a")), 60));
    }

    @Test
    void computesTheMetrics() {
        assertEquals(0.5, RetrievalQuality.recall(List.of("x", "a", "y"), Set.of("a", "b"), 10));
        assertEquals(0.5, RetrievalQuality.mrr(List.of("x", "a"), Set.of("a"), 10));
        assertEquals(
                1 / (Math.log(3) / Math.log(2)),
                RetrievalQuality.ndcg(List.of("x", "a"), Set.of("a"), 10),
                1e-12);
    }
}
