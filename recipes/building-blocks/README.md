# Building blocks

Eight primitives that most LLM applications are built from. Adapted from [daveebbelaar/ai-cookbook · agents/building-blocks](https://github.com/daveebbelaar/ai-cookbook/tree/main/agents/building-blocks).

The core idea: **most of an "AI agent" is ordinary software.** Use an LLM call only where code cannot solve the step, and invest in the context you give it. The [workflow patterns](../workflows) show how these blocks combine.

| Block | What it shows | LLM? |
|-------|---------------|------|
| [01 · Intelligence](01-intelligence) | One plain LLM call: text in, text out | yes |
| [02 · Memory](02-memory) | LLMs are stateless, so the application passes the conversation history | yes |
| [03 · Tools](03-tools) | The model asks for a function call. **Your code** executes it, in a bounded loop | yes |
| [04 · Validation](04-validation) | Structured output **plus** semantic checks in code, with one repair attempt | yes |
| [05 · Control](05-control) | The LLM classifies. Deterministic code decides what happens | yes (classify) |
| [06 · Recovery](06-recovery) | Retries with backoff for transient errors, fallback for everything else | yes |
| [07 · Feedback](07-feedback) | Human approval before anything goes out, asynchronous (`pending_approval`) | yes |
| [08 · Streaming](08-streaming) | The answer as text deltas, forwarded to the UI as they arrive (SSE) | yes |

Differences from the original:

- **Tools** uses a local, deterministic order lookup instead of a weather web API, so it is testable and needs no network.
- **Validation** adds code checks that structured output cannot express (value ranges), plus a repair loop.
- **Recovery** distinguishes retryable from permanent errors and uses exponential backoff.
- **Streaming** is an addition; the original has no streaming block.
- **Feedback** is asynchronous: without a decision the block returns `pending_approval` instead of blocking on console input.

All blocks run against the shared `chat` / `completeJson` interface (see [docs/porting-guide.md](../../docs/porting-guide.md)) and are fixture-tested in every language. Registry ids are `bb-<folder>`, e.g. `bb-03-tools`.
