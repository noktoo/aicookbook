# Eval · Retrieval quality

Scores every stage of the [hybrid retriever](../../knowledge/hybrid-retrieval) (BM25, dense, hybrid, reranked) against a labeled golden set. Use it to decide whether a change (embedding model, chunking, reranker, `candidate_k`) actually helps, and on which kind of query.

## Assets

- `golden-set.json`: 20 questions about the agentic-rag notes, each with the chunk ids that answer it (`relevant`) and a `kind`: `keyword` (shares rare terms with the answer) or `paraphrase` (says it differently).
- `config.json`: `k` (10), `stages`, `target_recipe`.
- `fixtures/cases.json`: expected metrics with the mock client (hash embedder).

## Spec

Input `{ "rerank": true, "limit": null }`. `limit` takes the first n queries (cheap smoke runs). Without `rerank`, the `reranked` stage is skipped.

Build the hybrid index once, then for every query compute the rankings and, per stage, with binary relevance and `k`:

- **Recall@k** = |relevant ∩ top k| / |relevant|
- **MRR@k** = 1 / position of the first relevant result in the top k, else 0
- **NDCG@k** = DCG / IDCG with DCG = Σ over positions i ≤ k of rel_i / log2(i + 1) and IDCG = the same for the ideal ranking (min(|relevant|, k) relevant results first)

Result `{ "queries", "k", "stages": { stage: { "recall", "mrr", "ndcg" } }, "per_query": [{ "id", "kind", "ndcg": { stage: value } }] }`. Stage values are means over the queries. All numbers are rounded half-up to 4 decimals (`floor(x · 10000 + 0.5) / 10000`), the same in every language.

## Reading the numbers

With the hash embedder (mock and `EMBEDDING_PROVIDER=hash`), dense is a weak keyword matcher, and hybrid falls below BM25. With real embeddings, expect dense to win on the `paraphrase` queries, BM25 on the `keyword` ones, hybrid to be at least as good as the better of the two on average, and the reranker to raise MRR and NDCG most. Compare `per_query` by `kind` to see where each stage wins.

## Production notes

- **20 queries is a smoke test, not a benchmark.** For decisions, label 100+ queries from real user questions, and keep a held-out part you don't tune on.
- **Label with care.** Missing labels punish correct results. Pool the top results of several systems and judge those (by people, or by an LLM judge you have checked against people).
- **Track it over time.** Run it in CI on index or model changes and fail on a drop beyond noise, like the [routing eval](../routing-accuracy).
