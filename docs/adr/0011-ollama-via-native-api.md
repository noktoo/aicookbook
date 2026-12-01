# 0011: Ollama as a third provider through its native API, plain HTTP

- Status: Accepted
- Date: 2026-12-01

## Context

The recipes should also run on local models, for data that must not leave the company, for offline development and to compare local and hosted models with the same evals. Ollama is the common way to run them. It offers two APIs: its native `/api/chat` and an OpenAI-compatible subset under `/v1` (Chat Completions and, since v0.13.3, a stateless Responses API). ADR 0002 prefers official provider SDKs; Ollama has official libraries for Python and JavaScript only.

## Decision

- Add `ollama` as a provider behind the existing `LlmClient` (`LLM_PROVIDER=ollama`), with `completeJson` and `chat` like the other two.
- Use the **native `/api/chat`**: JSON schema in `format` for structured output, `tools[{ type: "function", function }]` for tool calling. Both are documented there; on `/v1/responses`, tool calling is documented but JSON schema output (`text.format`) is not.
- Call it with **plain HTTP** in all four languages (urllib, fetch, `HttpClient`, `java.net.http`). The request is one POST with a small JSON body, so an SDK would add a dependency in two languages and nothing in the other two.
- Default model `qwen3:8b` (tool calling and structured output, runs on ordinary hardware), overridable with `LLM_MODEL`. `OLLAMA_HOST`, `OLLAMA_API_KEY` and `OLLAMA_THINK` configure the rest.
- Wire tests against a fake server in every language; a weekly workflow runs a few recipes against a real Ollama with a small model.

## Alternatives considered

- **OpenAI SDK with `base_url` pointing to Ollama's `/v1`**: least code, but it relies on undocumented behaviour for structured output and couples the Ollama path to OpenAI SDK changes.
- **Official `ollama` libraries (Python, JavaScript)**: idiomatic in two languages, but C# and Java would still need HTTP, and the four adapters would differ for no gain.
- **A framework that supports many local backends** (LangChain, Spring AI, Semantic Kernel): ruled out by ADR 0002.

## Consequences

- The adapter maps HTTP and connection errors to `LlmError` itself (no SDK does it), with messages that say what to do (`ollama serve`, `ollama pull <model>`).
- Ollama's tool calls have no ids; the adapter generates them so the neutral message format keeps working.
- Ollama enforces the JSON schema with constrained decoding, so `completeJson` returns valid JSON even on small models. Decision quality is another matter and is measured with the evals, not assumed.
- Ollama's cloud does not support structured outputs at the time of writing; the provider is meant for local servers.
