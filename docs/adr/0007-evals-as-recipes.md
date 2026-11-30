# 0007: Evals as recipes

- Status: Accepted
- Date: 2026-11-30

## Context

Fixture tests (ADR 0004) prove control flow, not answer quality. Prompt and model changes need a repeatable quality measurement before they ship.

## Decision

Quality is measured with **evals that are themselves recipes** under `recipes/evals/`: a versioned golden set (input plus expected label), a target recipe, and deterministic scoring (accuracy, per-label precision and recall, a threshold for pass or fail). Evals run against real providers on demand, and their **scoring** is fixture-tested with the mock client like any other recipe.

## Alternatives considered

- **An external eval platform only**: powerful, but not portable across the four languages and not reviewable in the repo.
- **LLM-as-judge for everything**: needed for free-text quality, but noisy and expensive. Deterministic scoring comes first wherever a label exists.
- **Manual spot checks**: not repeatable.

## Consequences

- Prompt or model changes can be compared by number, the same way in every language.
- Golden sets need curation: they must cover edge cases and must not leak into prompts.
- LLM-as-judge evals for free-text outputs are a later extension (e.g. together with the evaluator–optimizer pattern).
