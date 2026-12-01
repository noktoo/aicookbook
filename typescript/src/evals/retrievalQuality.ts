// Eval · Retrieval quality: Recall@k, MRR@k and NDCG@k for every stage of the hybrid retriever.
// Spec: recipes/evals/retrieval-quality
import { Recipe } from "../assets.js";
import { HybridIndex, type Rankings } from "../knowledge/hybridRetrieval.js";
import type { LlmClient } from "../llm.js";
import { round4 } from "../text.js";

const recipe = new Recipe("evals/retrieval-quality");

type Stage = keyof Rankings;
interface GoldenQuery {
  id: string;
  query: string;
  kind: string;
  relevant: string[];
}
interface Metrics {
  recall: number;
  mrr: number;
  ndcg: number;
}

export const recall = (ranking: string[], relevant: Set<string>, k: number) =>
  ranking.slice(0, k).filter((d) => relevant.has(d)).length / relevant.size;

export function mrr(ranking: string[], relevant: Set<string>, k: number): number {
  const position = ranking.slice(0, k).findIndex((d) => relevant.has(d));
  return position < 0 ? 0 : 1 / (position + 1);
}

/** Binary relevance: DCG = sum rel_i / log2(i + 1), normalised by the ideal ranking. */
export function ndcg(ranking: string[], relevant: Set<string>, k: number): number {
  let dcg = 0;
  ranking.slice(0, k).forEach((d, i) => {
    if (relevant.has(d)) dcg += 1 / Math.log2(i + 2);
  });
  let ideal = 0;
  for (let i = 1; i <= Math.min(relevant.size, k); i++) ideal += 1 / Math.log2(i + 1);
  return dcg / ideal;
}

export interface RetrievalQualityResult {
  queries: number;
  k: number;
  stages: Partial<Record<Stage, Metrics>>;
  per_query: { id: string; kind: string; ndcg: Partial<Record<Stage, number>> }[];
}

export async function run(
  llm: LlmClient,
  input: { rerank?: boolean; limit?: number | null },
): Promise<RetrievalQualityResult> {
  const config = recipe.config<{ k: number; stages: Stage[] }>();
  const k = config.k;
  const rerank = input.rerank ?? true;
  let queries = recipe.json<{ queries: GoldenQuery[] }>("golden-set.json").queries;
  if (input.limit) queries = queries.slice(0, input.limit);
  const stages = config.stages.filter((s) => rerank || s !== "reranked");

  const index = await HybridIndex.build(llm); // embeds the corpus once for all queries
  const totals = Object.fromEntries(stages.map((s) => [s, { recall: 0, mrr: 0, ndcg: 0 }])) as Record<Stage, Metrics>;
  const perQuery: RetrievalQualityResult["per_query"] = [];
  for (const q of queries) {
    const relevant = new Set(q.relevant);
    const rankings = await index.rankings(q.query, rerank);
    const row: RetrievalQualityResult["per_query"][number] = { id: q.id, kind: q.kind, ndcg: {} };
    for (const stage of stages) {
      const ranking = rankings[stage] ?? [];
      totals[stage].recall += recall(ranking, relevant, k);
      totals[stage].mrr += mrr(ranking, relevant, k);
      const value = ndcg(ranking, relevant, k);
      totals[stage].ndcg += value;
      row.ndcg[stage] = round4(value);
    }
    perQuery.push(row);
  }

  const n = queries.length;
  const summary = Object.fromEntries(
    stages.map((s) => [
      s,
      {
        recall: n ? round4(totals[s].recall / n) : 0,
        mrr: n ? round4(totals[s].mrr / n) : 0,
        ndcg: n ? round4(totals[s].ndcg / n) : 0,
      },
    ]),
  );
  return { queries: n, k, stages: summary, per_query: perQuery };
}
