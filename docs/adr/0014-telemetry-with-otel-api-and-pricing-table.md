# 0014: Telemetry with the OpenTelemetry API only, a listener hook and a versioned price table

- Status: Accepted
- Date: 2026-12-01

## Context

Agents and retrieval recipes make many calls; without usage and cost per call, budgets and model choices are guesswork. OpenTelemetry's GenAI semantic conventions define span names and attributes for model calls (still at Development status in 2026). The SDKs report token usage in different shapes, and none reports cost.

## Decision

- Instrument the three provider clients ourselves with one `observe` helper per language: a CLIENT span `{operation} {model}` with `gen_ai.provider.name`, `gen_ai.operation.name`, `gen_ai.request.model`, `gen_ai.usage.*`, and `error.type` on failure.
- Depend only on the **OpenTelemetry API** (or .NET's built-in `ActivitySource`), never an SDK or exporter: libraries emit, applications decide where telemetry goes.
- Add a plain **listener hook** (`LlmCall` records) next to the spans, so a test, a CLI or a budget guard can see usage without an OpenTelemetry pipeline. `UsageMeter` is the first listener.
- Keep **list prices in `recipes/pricing.json`** with an `as_of` date and sources; unknown models yield no cost instead of a guess. The quarterly review checks the table.

## Alternatives considered

- **Auto-instrumentation packages** (OpenLLMetry, OpenInference, vendor SDK hooks): richer, but uneven across the four languages and providers, and they would hide what the recipe shows.
- **Cost from the provider bill or usage APIs**: exact, but delayed and account-wide; per-call estimates are what you need to compare designs and enforce budgets.
- **Recording prompts and completions on spans**: useful for debugging but carries user data; left out by default (best practices §4).

## Consequences

- Every new provider client must call `observe` and map its usage fields.
- Cost figures are estimates: batch, cache, regional and tiered prices are not modelled.
- The semantic conventions may still change; attribute names are in one place per language.
