// Hybrid retrieval: BM25 + dense embeddings, fused with RRF, optionally reranked by an LLM.
// Spec: recipes/knowledge/hybrid-retrieval
import { readdirSync, readFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";
import { tokenize } from "../text.js";

const recipe = new Recipe("knowledge/hybrid-retrieval");

interface Config {
  corpus_dir: string;
  bm25: { k1: number; b: number };
  rrf_k: number;
  candidate_k: number;
  top_k: number;
  rerank_candidates: number;
  rerank_max_chars: number;
  stopwords: string[];
}

export interface Chunk {
  id: string;
  title: string;
  body: string;
}

const chunkText = (c: Chunk) => `${c.title}\n${c.body}`;
const ordinal = (a: string, b: string) => (a < b ? -1 : a > b ? 1 : 0);

export const slugify = (heading: string): string =>
  heading
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "") || "section";

/** Structure-aware chunking: one chunk per heading section; the title is the heading path (contextual header). */
export function chunkMarkdown(file: string, content: string): Chunk[] {
  const chunks: Chunk[] = [];
  let stack: [number, string][] = [];
  let body: string[] = [];
  let slug = "preamble";
  const seen = new Map<string, number>();
  let inFence = false;

  const flush = () => {
    const text = body.join("\n").trim();
    if (!text) return;
    const count = (seen.get(slug) ?? 0) + 1;
    seen.set(slug, count);
    const unique = count === 1 ? slug : `${slug}-${count}`;
    chunks.push({ id: `${file}#${unique}`, title: stack.map(([, h]) => h).join(" > "), body: text });
  };

  for (const line of content.replaceAll("\r\n", "\n").split("\n")) {
    if (line.startsWith("```")) inFence = !inFence;
    const match = inFence ? null : /^(#{1,6})\s+(.*)$/.exec(line);
    if (match) {
      flush();
      const level = match[1]!.length;
      const heading = match[2]!.trim();
      stack = [...stack.filter(([l]) => l < level), [level, heading]];
      slug = slugify(heading);
      body = [];
    } else {
      body.push(line);
    }
  }
  flush();
  return chunks;
}

export function loadChunks(root?: string): Chunk[] {
  const folder = root ?? resolve(recipe.root, recipe.config<Config>().corpus_dir);
  return readdirSync(folder)
    .filter((name) => name.endsWith(".md"))
    .sort(ordinal)
    .flatMap((name) => chunkMarkdown(name, readFileSync(join(folder, name), "utf-8")));
}

/** Okapi BM25 with idf = ln(1 + (N - df + 0.5) / (df + 0.5)). Query terms count once. */
export class Bm25 {
  private readonly tf: Map<string, number>[];
  private readonly lengths: number[];
  private readonly avgdl: number;
  private readonly idf = new Map<string, number>();

  constructor(
    docs: string[][],
    private readonly k1: number,
    private readonly b: number,
  ) {
    this.tf = docs.map(counts);
    this.lengths = docs.map((d) => d.length);
    this.avgdl = docs.length ? this.lengths.reduce((a, x) => a + x, 0) / docs.length : 0;
    const df = new Map<string, number>();
    for (const c of this.tf) for (const term of c.keys()) df.set(term, (df.get(term) ?? 0) + 1);
    for (const [term, d] of df) this.idf.set(term, Math.log(1 + (docs.length - d + 0.5) / (d + 0.5)));
  }

  scores(query: string[]): number[] {
    const terms = [...new Set(query)];
    return this.tf.map((c, i) => {
      let score = 0;
      for (const term of terms) {
        const tf = c.get(term) ?? 0;
        if (!tf) continue;
        const norm = tf + this.k1 * (1 - this.b + (this.b * this.lengths[i]!) / this.avgdl);
        score += (this.idf.get(term)! * tf * (this.k1 + 1)) / norm;
      }
      return score;
    });
  }
}

function counts(tokens: string[]): Map<string, number> {
  const m = new Map<string, number>();
  for (const t of tokens) m.set(t, (m.get(t) ?? 0) + 1);
  return m;
}

export function cosine(a: number[], b: number[]): number {
  let dot = 0;
  let na = 0;
  let nb = 0;
  for (let i = 0; i < Math.min(a.length, b.length); i++) dot += a[i]! * b[i]!;
  for (const x of a) na += x * x;
  for (const y of b) nb += y * y;
  return na && nb ? dot / (Math.sqrt(na) * Math.sqrt(nb)) : 0;
}

/** Sort by score (descending), ties by id (ordinal). */
export function rank(ids: string[], scores: number[], positiveOnly = false): string[] {
  return ids
    .map((id, i) => ({ id, score: scores[i]! }))
    .filter((p) => !positiveOnly || p.score > 0)
    .sort((a, b) => b.score - a.score || ordinal(a.id, b.id))
    .map((p) => p.id);
}

/** Reciprocal Rank Fusion: score(d) = sum over rankings of 1 / (k + rank), rank starting at 1. */
export function rrf(rankings: string[][], k: number): string[] {
  const scores = new Map<string, number>();
  for (const ranking of rankings) {
    ranking.forEach((doc, i) => scores.set(doc, (scores.get(doc) ?? 0) + 1 / (k + i + 1)));
  }
  return [...scores.entries()].sort((a, b) => b[1] - a[1] || ordinal(a[0], b[0])).map(([d]) => d);
}

export interface Rankings {
  bm25: string[];
  dense: string[];
  hybrid: string[];
  reranked: string[] | null;
}

/** BM25 statistics and corpus embeddings, built once and queried many times. */
export class HybridIndex {
  readonly config = recipe.config<Config>();
  readonly byId: Map<string, Chunk>;
  private readonly ids: string[];
  private readonly stopwords: Set<string>;
  private readonly bm25: Bm25;

  private constructor(
    private readonly llm: LlmClient,
    readonly chunks: Chunk[],
    private readonly vectors: number[][],
  ) {
    this.byId = new Map(chunks.map((c) => [c.id, c]));
    this.ids = chunks.map((c) => c.id);
    this.stopwords = new Set(this.config.stopwords);
    this.bm25 = new Bm25(
      chunks.map((c) => this.terms(chunkText(c))),
      this.config.bm25.k1,
      this.config.bm25.b,
    );
  }

  static async build(llm: LlmClient, chunks: Chunk[] = loadChunks()): Promise<HybridIndex> {
    return new HybridIndex(llm, chunks, await llm.embed(chunks.map(chunkText)));
  }

  private terms(text: string): string[] {
    return tokenize(text).filter((t) => !this.stopwords.has(t));
  }

  async rankings(query: string, rerank: boolean): Promise<Rankings> {
    const c = this.config;
    const bm25 = rank(this.ids, this.bm25.scores(this.terms(query)), true).slice(0, c.candidate_k);
    const [queryVector] = await this.llm.embed([query]);
    const dense = rank(
      this.ids,
      this.vectors.map((v) => cosine(queryVector!, v)),
    ).slice(0, c.candidate_k);
    const hybrid = rrf([bm25, dense], c.rrf_k);
    const reranked = rerank ? await this.rerank(query, hybrid.slice(0, c.rerank_candidates)) : null;
    return { bm25, dense, hybrid, reranked };
  }

  /** LLM as a listwise reranker: scores 0-3, ties keep the hybrid order; missing ids go last. */
  async rerank(query: string, candidates: string[]): Promise<string[]> {
    if (!candidates.length) return [];
    const limit = this.config.rerank_max_chars;
    const blocks = candidates.map((id) => {
      const chunk = this.byId.get(id)!;
      return `[${id}] ${chunk.title}\n${[...chunk.body].slice(0, limit).join("")}`;
    });
    const answer = (await this.llm.completeJson(
      recipe.prompt("rerank_system"),
      recipe.prompt("rerank_user", { query, candidates: blocks.join("\n\n") }),
      "rerank",
      recipe.schema("rerank"),
    )) as { scores?: { id: string; relevance: number }[] };
    const relevance = new Map<string, number>();
    for (const item of answer.scores ?? []) {
      if (candidates.includes(item.id) && !relevance.has(item.id)) relevance.set(item.id, item.relevance);
    }
    const order = new Map(candidates.map((id, i) => [id, i]));
    return [...candidates].sort(
      (a, b) => (relevance.get(b) ?? -1) - (relevance.get(a) ?? -1) || order.get(a)! - order.get(b)!,
    );
  }
}

export interface HybridResult {
  query: string;
  rankings: Rankings;
  results: { id: string; title: string; text: string }[];
}

export async function run(llm: LlmClient, input: { query: string; rerank?: boolean }): Promise<HybridResult> {
  const index = await HybridIndex.build(llm);
  const rerank = input.rerank ?? true;
  const rankings = await index.rankings(input.query, rerank);
  const topK = index.config.top_k;
  const final = (rerank ? rankings.reranked : rankings.hybrid) ?? [];
  console.info(
    `hybrid retrieval: ${JSON.stringify({ hybrid: rankings.hybrid.slice(0, 3), reranked: rankings.reranked?.slice(0, 3) })}`,
  );
  return {
    query: input.query,
    rankings: {
      bm25: rankings.bm25.slice(0, topK),
      dense: rankings.dense.slice(0, topK),
      hybrid: rankings.hybrid.slice(0, topK),
      reranked: rankings.reranked?.slice(0, topK) ?? null,
    },
    results: final.slice(0, topK).map((id) => {
      const chunk = index.byId.get(id)!;
      return { id, title: chunk.title, text: chunk.body };
    }),
  };
}
