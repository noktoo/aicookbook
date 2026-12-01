# Hybrid retrieval

[Agentic RAG](../agentic-rag) lets the model grep the files. That works when the question shares words with the answer (identifiers, error codes, names). It fails when the question **paraphrases** the documents: "billed two times" against a note that says "charged twice". Hybrid retrieval is the index-based answer to that: **BM25** for exact terms, **dense embeddings** for meaning, **Reciprocal Rank Fusion** to combine them, and a **reranker** on the top candidates.

```mermaid
graph LR
    Q[Query] --> B[BM25]
    Q --> D[Dense: cosine on embeddings]
    B --> F[RRF k=60]
    D --> F
    F --> R[LLM reranker on the top 10]
    R --> T[Top 5]
```

Ported from [knowledge/hybrid-retrieval](https://github.com/daveebbelaar/ai-cookbook/tree/main/knowledge/hybrid-retrieval) (Python with `bm25s`, OpenAI embeddings, Cohere rerank, FiQA dataset). Here every stage is plain code in four languages, the reranker is an LLM call through `completeJson`, and the corpus is the agentic-rag notes, so both recipes can be compared on the same data. The [retrieval-quality eval](../../evals/retrieval-quality) measures every stage.

## Assets

`config.json`, `prompts/rerank_system.md`, `prompts/rerank_user.md` (`{{query}}`, `{{candidates}}`), `schemas/rerank.json`, `fixtures/cases.json`, `fixtures/chunks.json` (the exact chunk ids and titles every language must produce). The corpus is `corpus_dir` = `../agentic-rag/notes`.

`config.json`: `bm25.k1` (1.2), `bm25.b` (0.75), `rrf_k` (60), `candidate_k` (20, per retriever), `top_k` (5, returned), `rerank_candidates` (10), `rerank_max_chars` (600, per candidate body), `stopwords` (removed for BM25 only).

## Spec

**Text rules** (shared with the hash embedder): `tokenize` = lowercase, split on `[^a-z0-9]+`, drop empty strings. BM25 terms = tokens minus `stopwords`.

**Chunking** (structure-aware, one chunk per heading section). Files `*.md` in `corpus_dir`, sorted by name (ordinal). For each file, normalise `\r\n` to `\n`, split on `\n`:
- A line starting with ```` ``` ```` toggles a code fence. Outside fences, `^(#{1,6})\s+(.*)$` is a heading (level = number of `#`, text trimmed).
- On a heading: emit the current chunk, drop stack entries with level ≥ the new level, push the heading, start a new body.
- Emit = body lines joined with `\n`, trimmed; skip if empty. `slug` = heading text lowercased, `[^a-z0-9]+` → `-`, `-` trimmed at both ends, `section` if empty (`preamble` before the first heading). A slug that already occurred in the same file gets `-2`, `-3`, … `id` = `{file}#{slug}`, `title` = heading texts of the stack joined with ` > ` (a contextual header), `text` = `title + "\n" + body` (what is indexed and embedded).

**BM25** (Okapi): `idf(t) = ln(1 + (N - df + 0.5) / (df + 0.5))`; `score = Σ idf(t) · tf · (k1 + 1) / (tf + k1 · (1 - b + b · dl / avgdl))` over the **distinct** query terms in order of first occurrence; `dl` = number of terms of the chunk. Only chunks with score > 0 are ranked.

**Dense**: `embed` all chunk texts once (one call), then the query; cosine similarity (0 if a vector has zero norm).

**Ranking**: by score descending, ties by id (ordinal). Each retriever keeps its top `candidate_k`.

**RRF**: `score(d) = Σ 1 / (rrf_k + rank)` over the BM25 list, then the dense list (rank from 1); sorted descending, ties by id.

**Rerank** (if `rerank`, default true): the first `rerank_candidates` of the hybrid list go to `completeJson(rerank_system, rerank_user, "rerank", schema)`. Candidates are `[{id}] {title}\n{body, first rerank_max_chars characters}` joined by a blank line. Result `{ scores: [{ id, relevance 0-3 }] }`: ignore ids that are not candidates and repeats of an id (first wins); a candidate without a score gets -1. Sort by relevance descending, ties by hybrid position.

Input `{ "query": "string", "rerank": true }` → result
`{ "query", "rankings": { "bm25": [...], "dense": [...], "hybrid": [...], "reranked": [...] | null }, "results": [{ "id", "title", "text" }] }`
Every ranking is cut to `top_k`; `results` = the reranked list (or hybrid without rerank), first `top_k`, `text` = the chunk body.

## Embeddings

`embed(texts)` is part of `LlmClient`. `EMBEDDING_PROVIDER` chooses who embeds (default: the chat provider; Anthropic has no embeddings API, so it defaults to OpenAI), `EMBEDDING_MODEL` the model.

| `EMBEDDING_PROVIDER` | Default model | Notes |
|---|---|---|
| `openai` | `text-embedding-3-small` | Embeddings API via the SDK |
| `ollama` | `embeddinggemma` | `POST /api/embed` `{ model, input: [...] }` → `embeddings`; local and free (`ollama pull embeddinggemma`) |
| `hash` | – | Deterministic feature hashing (below). Offline, not semantic. The mock client always uses it, so fixtures need no stored vectors |

Hash embedder: 256 dimensions; for each token `h = FNV-1a 32(utf-8)`; `v[h % 256] += (bit 16 of h set ? -1 : +1)`; L2-normalise (a zero vector stays zero).

With the hash embedder, "dense" is just a noisier keyword match and hybrid is worse than BM25 alone. That is expected and visible in the eval fixture. Run the eval with real embeddings to see what the dense stage adds on the paraphrase queries.

## Production notes

- **Measure before tuning.** Every knob (chunking, embedding model, `candidate_k`, reranker) changes the [eval](../../evals/retrieval-quality) numbers; change one at a time. Without a labeled set you are measuring vibes. Generate queries from your own documents with an LLM, then have a person check the labels.
- **Rank fusion, not score fusion.** BM25 scores are unbounded, cosine is in [-1, 1]; averaging them breaks. RRF needs no calibration and k=60 is the long-standing default.
- **Rerankers.** A dedicated cross-encoder (Cohere Rerank, Voyage rerank, or the open-weight BGE reranker) is faster and cheaper per call than an LLM and usually the production choice. The LLM reranker here keeps the recipe provider-neutral and shows the idea; it also lets you rerank on criteria a cross-encoder can't express.
- **Chunk by structure.** Headings are free, meaningful boundaries; a contextual header (the heading path) makes short sections findable. Long sections still need a size cap with overlap.
- **Storage is a deployment detail.** For thousands of chunks, an in-memory matrix is enough. Beyond that, pgvector, Qdrant or LanceDB replace the cosine loop, and the database's full-text search or a BM25 library replaces the scorer; the pipeline stays the same.
- **Re-embed on model change.** Vectors from different embedding models are not comparable. Store the model name with the index and rebuild when it changes.
- **Combine with agentic RAG.** A `search` tool backed by this pipeline next to `grep` gives an agent both exact and semantic lookup.
