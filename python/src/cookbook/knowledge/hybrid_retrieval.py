"""Hybrid retrieval: BM25 + dense embeddings, fused with RRF, optionally reranked by an LLM.
Spec: recipes/knowledge/hybrid-retrieval."""

from __future__ import annotations

import logging
import math
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient
from cookbook.text import tokenize

logger = logging.getLogger(__name__)
recipe = Recipe("knowledge/hybrid-retrieval")

_HEADING = re.compile(r"^(#{1,6})\s+(.*)$")
_SLUG = re.compile(r"[^a-z0-9]+")


@dataclass
class Chunk:
    id: str
    title: str
    body: str

    @property
    def text(self) -> str:
        return f"{self.title}\n{self.body}"


def slugify(heading: str) -> str:
    return _SLUG.sub("-", heading.lower()).strip("-") or "section"


def chunk_markdown(file: str, content: str) -> list[Chunk]:
    """Structure-aware chunking: one chunk per heading section; the title is the heading path (contextual header)."""
    chunks: list[Chunk] = []
    stack: list[tuple[int, str]] = []
    body: list[str] = []
    slug = "preamble"
    seen: dict[str, int] = {}
    in_fence = False

    def flush() -> None:
        text = "\n".join(body).strip()
        if text:
            seen[slug] = seen.get(slug, 0) + 1
            unique = slug if seen[slug] == 1 else f"{slug}-{seen[slug]}"
            chunks.append(Chunk(f"{file}#{unique}", " > ".join(h for _, h in stack), text))

    for line in content.replace("\r\n", "\n").split("\n"):
        if line.startswith("```"):
            in_fence = not in_fence
        match = None if in_fence else _HEADING.match(line)
        if match:
            flush()
            level, heading = len(match.group(1)), match.group(2).strip()
            stack = [(lvl, h) for lvl, h in stack if lvl < level] + [(level, heading)]
            slug, body = slugify(heading), []
        else:
            body.append(line)
    flush()
    return chunks


def load_chunks(root: Path | None = None) -> list[Chunk]:
    folder = root or (recipe.root / recipe.config()["corpus_dir"]).resolve()
    chunks: list[Chunk] = []
    for path in sorted(folder.glob("*.md"), key=lambda p: p.name):
        chunks += chunk_markdown(path.name, path.read_text("utf-8"))
    return chunks


class Bm25:
    """Okapi BM25 with idf = ln(1 + (N - df + 0.5) / (df + 0.5)). Query terms count once."""

    def __init__(self, docs: list[list[str]], k1: float, b: float) -> None:
        self.k1, self.b = k1, b
        self.tf = [_counts(d) for d in docs]
        self.lengths = [len(d) for d in docs]
        self.avgdl = sum(self.lengths) / len(docs) if docs else 0.0
        df: dict[str, int] = {}
        for counts in self.tf:
            for term in counts:
                df[term] = df.get(term, 0) + 1
        n = len(docs)
        self.idf = {t: math.log(1 + (n - d + 0.5) / (d + 0.5)) for t, d in df.items()}

    def scores(self, query: list[str]) -> list[float]:
        terms = list(dict.fromkeys(query))
        result = []
        for counts, length in zip(self.tf, self.lengths, strict=True):
            score = 0.0
            for term in terms:
                tf = counts.get(term, 0)
                if tf:
                    norm = tf + self.k1 * (1 - self.b + self.b * length / self.avgdl)
                    score += self.idf[term] * tf * (self.k1 + 1) / norm
            result.append(score)
        return result


def _counts(tokens: list[str]) -> dict[str, int]:
    counts: dict[str, int] = {}
    for t in tokens:
        counts[t] = counts.get(t, 0) + 1
    return counts


def cosine(a: list[float], b: list[float]) -> float:
    dot = sum(x * y for x, y in zip(a, b, strict=True))
    na = math.sqrt(sum(x * x for x in a))
    nb = math.sqrt(sum(y * y for y in b))
    return dot / (na * nb) if na and nb else 0.0


def rank(ids: list[str], scores: list[float], positive_only: bool = False) -> list[str]:
    """Sort by score (descending), ties by id (ordinal)."""
    pairs = [(s, i) for i, s in zip(ids, scores, strict=True) if not positive_only or s > 0]
    return [i for _, i in sorted(pairs, key=lambda p: (-p[0], p[1]))]


def rrf(rankings: list[list[str]], k: int) -> list[str]:
    """Reciprocal Rank Fusion: score(d) = sum over rankings of 1 / (k + rank), rank starting at 1."""
    scores: dict[str, float] = {}
    for ranking in rankings:
        for position, doc in enumerate(ranking, start=1):
            scores[doc] = scores.get(doc, 0.0) + 1.0 / (k + position)
    return [d for d, _ in sorted(scores.items(), key=lambda p: (-p[1], p[0]))]


class HybridIndex:
    """BM25 statistics and corpus embeddings, built once and queried many times."""

    def __init__(self, llm: LlmClient, chunks: list[Chunk] | None = None) -> None:
        self.config = recipe.config()
        self.chunks = chunks if chunks is not None else load_chunks()
        self.by_id = {c.id: c for c in self.chunks}
        self.ids = [c.id for c in self.chunks]
        stopwords = set(self.config["stopwords"])
        self._stopwords = stopwords
        self.bm25 = Bm25([self._terms(c.text) for c in self.chunks], **self.config["bm25"])
        self.vectors = llm.embed([c.text for c in self.chunks])
        self.llm = llm

    def _terms(self, text: str) -> list[str]:
        return [t for t in tokenize(text) if t not in self._stopwords]

    def rankings(self, query: str, rerank: bool) -> dict[str, list[str] | None]:
        c = self.config
        candidates = c["candidate_k"]
        bm25 = rank(self.ids, self.bm25.scores(self._terms(query)), positive_only=True)[:candidates]
        query_vector = self.llm.embed([query])[0]
        dense = rank(self.ids, [cosine(query_vector, v) for v in self.vectors])[:candidates]
        hybrid = rrf([bm25, dense], c["rrf_k"])
        reranked = self.rerank(query, hybrid[: c["rerank_candidates"]]) if rerank else None
        return {"bm25": bm25, "dense": dense, "hybrid": hybrid, "reranked": reranked}

    def rerank(self, query: str, candidates: list[str]) -> list[str]:
        """LLM as a listwise reranker: scores 0-3, ties keep the hybrid order; missing ids go last."""
        if not candidates:
            return []
        limit = self.config["rerank_max_chars"]
        blocks = [f"[{cid}] {self.by_id[cid].title}\n{self.by_id[cid].body[:limit]}" for cid in candidates]
        answer = self.llm.complete_json(
            recipe.prompt("rerank_system"),
            recipe.prompt("rerank_user", query=query, candidates="\n\n".join(blocks)),
            "rerank",
            recipe.schema("rerank"),
        )
        relevance: dict[str, int] = {}
        for item in answer.get("scores", []):
            if item["id"] in candidates and item["id"] not in relevance:
                relevance[item["id"]] = item["relevance"]
        order = {cid: i for i, cid in enumerate(candidates)}
        return sorted(candidates, key=lambda cid: (-relevance.get(cid, -1), order[cid]))


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    index = HybridIndex(llm)
    rerank = input.get("rerank", True)
    rankings = index.rankings(input["query"], rerank)
    top_k = index.config["top_k"]
    final = (rankings["reranked"] if rerank else rankings["hybrid"]) or []
    logger.info("hybrid retrieval: %s", {k: (v or [])[:3] for k, v in rankings.items()})
    return {
        "query": input["query"],
        "rankings": {stage: (ids[:top_k] if ids is not None else None) for stage, ids in rankings.items()},
        "results": [{"id": cid, "title": index.by_id[cid].title, "text": index.by_id[cid].body} for cid in final[:top_k]],
    }
