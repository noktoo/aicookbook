# 0010: Agentic RAG with plain file tools, a submit tool and citation checks in code

- Status: Accepted
- Date: 2026-11-30

## Context

The original `knowledge/agentic-rag` uses Pydantic AI: tools are Python functions, the answer type is a Pydantic model (`output_type`), the turn cap is `UsageLimits`, and the production version calls `ripgrep` as a subprocess. None of that exists in the same form in the other three languages, and ADR 0002 rules out LLM frameworks.

## Decision

- Implement `list_files`, `grep` and `read_file` as **plain code in each language** over a shared `notes/` folder, with the production defaults of the original (bounded results, bounded reads, path sandbox, errors as results). Their exact behaviour is fixed by `fixtures/tools.json`.
- Search with the **language's own regex engine** instead of `ripgrep`, so the recipe runs without an external binary and the tests are deterministic. Results are sorted by file name, not by modification time.
- Get the structured answer through a **`submit_answer` tool** in the neutral `chat` loop (ADR 0008), the same trick Pydantic AI uses internally for `output_type`. Code **verifies every citation** (file, line, quote) and returns failures to the model as a tool error; only a verified answer ends the loop.
- Cap the loop with `max_steps` in `config.json`.

## Alternatives considered

- **ripgrep as a subprocess in every language**: what the original does in production and what coding agents use. It adds an install requirement on every machine and CI job and makes results depend on file modification times. Documented as the production upgrade in the recipe.
- **A final `completeJson` call to structure a prose answer**: one more call and the citations would come from a model that no longer sees the tool results reliably. The submit tool keeps answer and evidence in one turn.
- **Embeddings and a vector store** (semantic RAG): a different pattern with more infrastructure; the recipe compares the two instead.

## Consequences

- The four implementations stay small and behave identically, including error texts.
- Regex flavours differ at the edges (lookbehind, Unicode classes); fixtures stick to the common subset, and a model-written pattern may compile in one language and not another. That is reported to the model like any other tool error.
- Python, TypeScript and Java regex engines have no match timeout; ReDoS protection is a production note (linear-time engine or timeout), and .NET uses its timeout.
- The citation check proves that a quote exists, not that it supports the claim.
