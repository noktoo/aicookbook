# 0015: Streaming as a client method next to chat, Server-Sent Events to the UI

- Status: Accepted
- Date: 2026-12-01

## Context

Chat UIs show the answer while it is generated; without that, a 20-second answer looks like a hang. All three providers stream, each with its own event format (Anthropic and OpenAI over SSE with typed events, Ollama as NDJSON). The recipes so far only used complete responses, and the Angular client waited for the whole result.

## Decision

- Add `streamText(system, messages)` to `LlmClient`, **text only, no tools**. Each language uses its idiomatic stream type: Python generator, TypeScript `AsyncIterable`, C# `IAsyncEnumerable`, Java a `Consumer<String>` callback (the SDKs' `StreamResponse` is blocking and the rest of the Java code is synchronous).
- Map the provider events in the adapters (official SDK streaming for Anthropic and OpenAI, NDJSON over plain HTTP for Ollama) and record usage when the final event arrives. Telemetry keeps the span open until the stream ends.
- One building block, `bb-08-streaming`, shows the pattern; its `run` collects the deltas, so it is fixture-tested like every other recipe (`mock.stream`).
- The server exposes streaming as **Server-Sent Events** on `POST /api/recipes/{id}/stream` for recipes that opt in. The browser reads the response body with `fetch` (EventSource cannot POST).

## Alternatives considered

- **Streaming tool calls too**: tool arguments arrive as partial JSON fragments that must be assembled; the SDKs have helpers for it, but a neutral version would double the adapter code for little teaching value. Tool turns use `chat`; only the final answer streams.
- **WebSockets**: bidirectional, but needs more infrastructure and has no advantage for one-way text.
- **Streaming every recipe**: most recipes return structured results that are only useful when complete.

## Consequences

- Usage is only known at the end. An aborted stream may be recorded without token counts.
- Errors before the first delta keep normal HTTP status codes; afterwards they travel as an `error` event, so clients must handle both.
- Reverse proxies must not buffer the route (`X-Accel-Buffering: no` is set).
