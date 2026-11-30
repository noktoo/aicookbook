# 0003: Native structured outputs with a portable schema subset

- Status: Accepted
- Date: 2026-11-30

## Context

Every recipe step returns structured data that code decides on (gates, routes, aggregation). Older approaches either parse free text ("respond in JSON") or abuse forced tool calls. Both providers now offer native, schema-constrained output: Anthropic `output_config.format`, OpenAI Responses `text.format` with `strict: true`.

## Decision

Every LLM call uses the provider's **native structured output** with the recipe's JSON schema. Schemas use only the subset both strict modes accept: `type` (including `["string","null"]`), `properties`, `required` (all properties), `additionalProperties: false`, `items`, `enum`, `description`. Ranges and formats go into `description` and are checked in code.

## Alternatives considered

- **Free text plus parsing or repair**: fragile, needs retries and repair prompts.
- **Forced tool use as a JSON carrier**: works everywhere, but is a workaround, and its intent is less clear in the code.
- **Full JSON Schema (min/max, formats, oneOf)**: more expressive, but not portable across providers' strict modes.

## Consequences

- No parsing or repair code. Responses are valid against the schema unless the model refuses or hits `max_tokens`. Both cases are raised as `LlmError`.
- Value constraints (e.g. confidence in 0..1) are not enforced by the provider. Code must validate them where it matters.
- When adding a provider, check that its structured output accepts this subset.
