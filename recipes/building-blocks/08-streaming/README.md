# 08 · Streaming

The same call as [01 · Intelligence](../01-intelligence), but the answer arrives as a sequence of text deltas. Nothing about the model changes; what changes is **when the user sees the first words**. For a chat UI that is the difference between "it hangs" and "it is typing".

```mermaid
graph LR
    A[Prompt] --> B[LLM] -- delta --> C[UI]
    B -- delta --> C
    B -- delta --> C
```

| Step | Call |
|------|------|
| 1 | `streamText(system = prompts/system.md, messages = [user: input.prompt])` |
| 2 | Forward every delta as it arrives (the recipe counts them and joins them into the answer) |

Input `{ "prompt": "string" }` → result `{ "answer": "string", "chunks": 0 }`.

`streamText` is a client method next to `chat`, with one deliberate restriction: **no tools**. Streamed tool calls arrive as partial JSON fragments; assemble them with the SDK's helpers or use `chat` for tool turns and stream only the final answer.

| Language | Shape |
|----------|-------|
| Python | `Iterator[str]` (generator) |
| TypeScript | `AsyncIterable<string>` |
| C# | `IAsyncEnumerable<string>` |
| Java | `void streamText(system, messages, Consumer<String> onDelta)` |

Provider wiring: Anthropic `messages.stream` (text deltas), OpenAI Responses `stream: true` (`response.output_text.delta`), Ollama `/api/chat` with `stream: true` (one JSON object per line). The mock replays `mock.stream`: one list of chunks per call.

The TypeScript server exposes it as Server-Sent Events: `POST /api/recipes/bb-08-streaming/stream` sends `event: delta` per chunk, then `event: done` with the result (or `event: error`). The Angular app renders the answer while it arrives.

## Production notes

- Usage and cost are only known at the end of the stream. The clients record them when the final event arrives, so an aborted stream may have no token counts.
- Measure **time to first token** separately from total latency. It is the number users feel.
- Proxies buffer. Disable buffering for SSE routes (`X-Accel-Buffering: no` for nginx, no compression on the route).
- Cancel the upstream request when the client disconnects, otherwise you keep paying for tokens nobody reads.
- Validate or post-process only the complete text. A delta can end mid-word or mid-markdown.
