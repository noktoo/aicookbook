# 0012: Embeddings in the LLM abstraction, a deterministic hash embedder for tests, an LLM reranker

- Status: Accepted
- Date: 2026-12-01

## Context

Hybrid retrieval needs embeddings and a reranker. The original uses OpenAI embeddings, `bm25s` and Cohere Rerank, in Python only. The cookbook needs the same pipeline in four languages, deterministic fixture tests without stored vectors or API keys (ADR 0004), and a local option (ADR 0011). Anthropic offers no embeddings API.

## Decision

- Add `embed(texts)` to `LlmClient`. OpenAI uses its Embeddings API, Ollama `POST /api/embed`, Anthropic raises `embeddings_unsupported`. `EMBEDDING_PROVIDER` / `EMBEDDING_MODEL` choose the embedder independently of the chat provider; the factory composes the two (`WithEmbeddings`) when they differ, defaulting to OpenAI for Anthropic.
- A **hash embedder** (feature hashing with FNV-1a 32 into 256 dimensions, L2-normalised) with an exact cross-language spec. The mock client always embeds with it, so fixtures pin rankings and metrics without storing vectors. It is also selectable live (`EMBEDDING_PROVIDER=hash`) for offline demos, and documented as not semantic.
- BM25, RRF, chunking and metrics are **plain code**, specified to the level of tie-breaking, summation order and rounding so all four languages produce identical rankings and numbers.
- The reranker is an **LLM call through `completeJson`** (listwise, relevance 0–3), so it works with every provider. Dedicated cross-encoders are named as the production choice in the recipe.

## Alternatives considered

- **A separate `Embedder` interface passed alongside `LlmClient`**: cleaner in theory, but every registry entry, the HTTP server and the CLIs pass one client today. Folding `embed` into the client kept that contract and needs one wrapper for mixed providers.
- **Stored real embeddings in fixtures**: realistic, but large, provider-specific and stale after a model change.
- **Cohere or Voyage rerank APIs**: better rerankers, but another provider, key and SDK in four languages for one stage.
- **Library BM25 (`bm25s`, Lucene, …)**: different tokenisers and formulas per language would break cross-language fixtures.

## Consequences

- Every `LlmClient` implementation (and any future one) must provide `embed`.
- With the hash embedder the dense stage is a noisy keyword matcher; the eval fixture shows hybrid below BM25. Real comparisons need real embeddings, which the weekly Ollama run exercises.
- Exact numeric parity across languages depends on the specified operation order; changes to the formulas need fixture updates in one PR.
