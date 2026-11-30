# 0002: Official SDKs instead of LLM frameworks

- Status: Accepted
- Date: 2026-11-30

## Context

Every language has strong LLM frameworks (LangChain/LangGraph, Spring AI, LangChain4j, Microsoft Agent Framework / Semantic Kernel, Vercel AI SDK, Genkit, Koog). They hide the request and response mechanics. That is good for productivity, but hides exactly what this cookbook is meant to show. Frameworks also differ a lot between languages, which makes comparing the ports hard.

## Decision

Recipes use the **official provider SDKs** (Anthropic, OpenAI) behind one tiny interface per language (`LlmClient.completeJson(system, user, schemaName, schema)`). The patterns themselves (chaining, routing, …) are plain code. Framework-based implementations of the same patterns are **linked** (ADR 0006), not reimplemented.

## Alternatives considered

- **One framework per language**: less code, but four different abstractions and APIs, and no common mental model.
- **One cross-language framework**: none covers Python, TypeScript, C# and Java with the same API.
- **Raw HTTP**: maximum transparency, but re-implements retries, auth, types and streaming that the SDKs already handle.

## Consequences

- Every line of a recipe is visible and portable. The patterns transfer to any framework.
- We maintain provider adapters ourselves (~100 lines per language). Dependabot and the live smoke test keep them current.
- For production, adopting a framework is a legitimate choice. `docs/official-cookbooks.md` maps each pattern to its framework equivalent.
