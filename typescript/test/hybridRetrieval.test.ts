// Chunking, fusion, text helpers and metrics against the shared fixtures and hand-computed values.
import { describe, expect, it } from "vitest";
import { Recipe } from "../src/assets.js";
import { mrr, ndcg, recall } from "../src/evals/retrievalQuality.js";
import { chunkMarkdown, loadChunks, rrf } from "../src/knowledge/hybridRetrieval.js";
import { HashEmbedder } from "../src/llm.js";
import { fnv1a32, round4, tokenize } from "../src/text.js";

const recipe = new Recipe("knowledge/hybrid-retrieval");

describe("hybrid retrieval", () => {
  it("produces the shared chunk ids and titles", () => {
    expect(loadChunks().map(({ id, title }) => ({ id, title }))).toEqual(recipe.json("fixtures/chunks.json"));
  });

  it("skips code fences and numbers duplicate slugs", () => {
    const chunks = chunkMarkdown("f.md", "# T\nintro\n```\n# not a heading\n```\n## A\none\n## A\ntwo\n### Empty\n");
    expect(chunks.map(({ id, title }) => [id, title])).toEqual([
      ["f.md#t", "T"],
      ["f.md#a", "T > A"],
      ["f.md#a-2", "T > A"],
    ]);
  });

  it("shares the text helpers", () => {
    expect(tokenize("Hello, World! v2.0 — ÄRGER")).toEqual(["hello", "world", "v2", "0", "rger"]);
    expect(fnv1a32("deploy")).toBe(0x5cd3477e);
    expect(fnv1a32("")).toBe(0x811c9dc5);
    expect([round4(0.12345), round4(2 / 3)]).toEqual([0.1235, 0.6667]);
  });

  it("hash embedder is normalised and deterministic", async () => {
    const [a, b, empty] = await new HashEmbedder().embed(["nightly deploy", "nightly deploy", "!!!"]);
    expect(a).toEqual(b);
    expect(a).toHaveLength(256);
    expect(a!.reduce((s, x) => s + x * x, 0)).toBeCloseTo(1, 12);
    expect(empty!.every((x) => x === 0)).toBe(true);
  });

  it("fuses ranks, not scores", () => {
    expect(
      rrf(
        [
          ["a", "b", "c"],
          ["c", "a"],
        ],
        60,
      ),
    ).toEqual(["a", "c", "b"]);
  });

  it("computes the metrics", () => {
    expect(recall(["x", "a", "y"], new Set(["a", "b"]), 10)).toBe(0.5);
    expect(mrr(["x", "a"], new Set(["a"]), 10)).toBe(0.5);
    expect(ndcg(["x", "a"], new Set(["a"]), 10)).toBeCloseTo(1 / Math.log2(3), 12);
  });
});
