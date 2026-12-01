"""Eval · Retrieval quality: Recall@k, MRR@k and NDCG@k for every stage of the hybrid retriever.
Spec: recipes/evals/retrieval-quality."""

from __future__ import annotations

import logging
import math
from typing import Any

from cookbook.assets import Recipe
from cookbook.knowledge.hybrid_retrieval import HybridIndex
from cookbook.llm import LlmClient
from cookbook.text import round4

logger = logging.getLogger(__name__)
recipe = Recipe("evals/retrieval-quality")


def recall(ranking: list[str], relevant: set[str], k: int) -> float:
    return len(set(ranking[:k]) & relevant) / len(relevant)


def mrr(ranking: list[str], relevant: set[str], k: int) -> float:
    return next((1.0 / position for position, doc in enumerate(ranking[:k], start=1) if doc in relevant), 0.0)


def ndcg(ranking: list[str], relevant: set[str], k: int) -> float:
    """Binary relevance: DCG = sum rel_i / log2(i + 1), normalised by the ideal ranking."""
    dcg = sum(1.0 / math.log2(position + 1) for position, doc in enumerate(ranking[:k], start=1) if doc in relevant)
    ideal = sum(1.0 / math.log2(position + 1) for position in range(1, min(len(relevant), k) + 1))
    return dcg / ideal


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    config = recipe.config()
    k = config["k"]
    rerank = input.get("rerank", True)
    queries = recipe.json("golden-set.json")["queries"]
    if input.get("limit"):
        queries = queries[: input["limit"]]
    stages = [s for s in config["stages"] if rerank or s != "reranked"]

    index = HybridIndex(llm)  # embeds the corpus once for all queries
    totals = {s: {"recall": 0.0, "mrr": 0.0, "ndcg": 0.0} for s in stages}
    per_query = []
    for q in queries:
        relevant = set(q["relevant"])
        rankings = index.rankings(q["query"], rerank)
        row: dict[str, Any] = {"id": q["id"], "kind": q["kind"], "ndcg": {}}
        for stage in stages:
            ranking = rankings[stage] or []
            totals[stage]["recall"] += recall(ranking, relevant, k)
            totals[stage]["mrr"] += mrr(ranking, relevant, k)
            value = ndcg(ranking, relevant, k)
            totals[stage]["ndcg"] += value
            row["ndcg"][stage] = round4(value)
        per_query.append(row)
        logger.info("%s %s", q["id"], row["ndcg"])

    n = len(queries)
    summary = {s: {m: round4(v / n) if n else 0.0 for m, v in metrics.items()} for s, metrics in totals.items()}
    return {"queries": n, "k": k, "stages": summary, "per_query": per_query}
