"""Chunking, fusion and metrics of the hybrid retriever against the shared fixtures and hand-computed values."""

from __future__ import annotations

import math

from cookbook.assets import Recipe
from cookbook.evals.retrieval_quality import mrr, ndcg, recall
from cookbook.knowledge.hybrid_retrieval import chunk_markdown, load_chunks, rrf
from cookbook.llm import HashEmbedder, MockClient
from cookbook.text import fnv1a32, round4, tokenize
from cookbook.workflows import WORKFLOWS

RECIPE = Recipe("knowledge/hybrid-retrieval")


def test_chunks_match_the_shared_fixture() -> None:
    assert [{"id": c.id, "title": c.title} for c in load_chunks()] == RECIPE.json("fixtures/chunks.json")


def test_chunking_skips_fences_and_numbers_duplicates() -> None:
    chunks = chunk_markdown("f.md", "# T\nintro\n```\n# not a heading\n```\n## A\none\n## A\ntwo\n### Empty\n")
    assert [(c.id, c.title) for c in chunks] == [("f.md#t", "T"), ("f.md#a", "T > A"), ("f.md#a-2", "T > A")]
    assert "# not a heading" in chunks[0].body


def test_text_helpers_are_the_shared_definitions() -> None:
    assert tokenize("Hello, World! v2.0 — ÄRGER") == ["hello", "world", "v2", "0", "rger"]
    assert fnv1a32("deploy") == 0x5CD3477E
    assert fnv1a32("") == 0x811C9DC5
    assert round4(0.12345) == 0.1235 and round4(2 / 3) == 0.6667


def test_hash_embedder_is_normalised_and_deterministic() -> None:
    a, b, empty = HashEmbedder().embed(["nightly deploy", "nightly deploy", "!!!"])
    assert a == b and len(a) == 256
    assert math.isclose(sum(x * x for x in a), 1.0)
    assert not any(empty)


def test_rrf_combines_ranks_not_scores() -> None:
    assert rrf([["a", "b", "c"], ["c", "a"]], 60) == ["a", "c", "b"]


def test_metrics() -> None:
    assert recall(["x", "a", "y"], {"a", "b"}, 10) == 0.5
    assert mrr(["x", "a"], {"a"}, 10) == 0.5
    assert math.isclose(ndcg(["x", "a"], {"a"}, 10), 1 / math.log2(3))


def test_rerank_prompt_lists_the_candidates() -> None:
    case = next(c for c in RECIPE.cases() if c["id"] == "reranker-moves-the-answer-to-the-top")
    llm = MockClient(case["mock"])
    WORKFLOWS["kb-hybrid-retrieval"](llm, case["input"])
    (_, system, user) = next(c for c in llm.calls if c[0] == "rerank")
    assert "relevance" in system
    assert user.startswith(f"Query: {case['input']['query']}")
    assert user.count("\n[") == RECIPE.config()["rerank_candidates"]
