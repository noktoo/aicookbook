# 0001: Language-neutral recipe assets

- Status: Accepted
- Date: 2026-11-30

## Context

The cookbook implements each recipe in Python, TypeScript, C# and Java. If every language keeps its own prompts, schemas and thresholds, the ports drift apart within weeks: a prompt fix lands in one language, a threshold changes in another, and the "same" recipe behaves differently depending on the language.

## Decision

Everything that defines a recipe's **behaviour** lives once under `recipes/<area>/<recipe>/`: the spec (README), prompts (`{{var}}` templates), JSON schemas, `config.json` and `fixtures/cases.json`. Implementations load these at runtime (`COOKBOOK_RECIPES_DIR`) and contain only control flow.

## Alternatives considered

- **Prompts and schemas in code per language**: idiomatic, but drift is guaranteed and reviews have to cover four copies.
- **Code generation from a DSL**: removes drift, but adds a toolchain and makes the samples harder to read and copy.
- **Schemas derived from types** (Pydantic, Zod, records): nice for one language, but four sources of truth again.

## Consequences

- A prompt change applies to all languages at once and is tested by every language's fixture tests.
- Implementations need a small asset loader (~50 lines each) and a template renderer that fails on unknown variables.
- Types in typed languages (records, interfaces) duplicate the schema shape. The fixture tests catch mismatches.
- Copying a recipe into another project means copying its asset folder as well.
