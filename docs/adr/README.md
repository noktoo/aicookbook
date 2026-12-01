# Architecture decision records

Decisions that shape this repository, in the format: context, decision, alternatives, consequences. An accepted ADR is not edited later. If a decision changes, write a new ADR that supersedes it and set the old one's status to `Superseded by NNNN`.

| ADR | Decision | Status |
|-----|----------|--------|
| [0001](0001-language-neutral-recipe-assets.md) | Prompts, schemas, config and fixtures live once, outside the code | Accepted |
| [0002](0002-official-sdks-over-frameworks.md) | Official provider SDKs instead of LLM frameworks | Accepted |
| [0003](0003-native-structured-outputs.md) | Native structured outputs with a portable JSON Schema subset | Accepted |
| [0004](0004-mock-based-fixture-tests.md) | Deterministic fixture tests with a mock client. Live calls only in a scheduled smoke test | Accepted |
| [0005](0005-backend-proxy-for-ui-clients.md) | UI clients go through a backend. No API keys in the browser | Accepted |
| [0006](0006-link-official-cookbooks.md) | Link official cookbooks instead of copying them | Accepted |
| [0007](0007-evals-as-recipes.md) | Quality is measured with golden-set evals that are themselves recipes | Accepted |
| [0008](0008-provider-neutral-chat-and-tools.md) | A provider-neutral message and tool format for multi-turn chat | Accepted |
| [0009](0009-mcp-with-official-sdks.md) | MCP with the official SDKs, idiomatic servers, stdio as the common transport | Accepted |
| [0010](0010-agentic-rag-with-plain-tools.md) | Agentic RAG with plain file tools, a submit tool and citation checks in code | Accepted |
| [0011](0011-ollama-via-native-api.md) | Ollama as a third provider through its native API, plain HTTP | Accepted |
| [0012](0012-embeddings-and-hash-embedder.md) | Embeddings in the LLM abstraction, a deterministic hash embedder for tests, an LLM reranker | Accepted |
| [0013](0013-agent-runtime-without-agent-sdk.md) | Agent harness and subagents as plain code around the neutral loop, policies as hooks | Accepted |
| [0014](0014-telemetry-with-otel-api-and-pricing-table.md) | Telemetry with the OpenTelemetry API only, a listener hook and a versioned price table | Accepted |
| [0015](0015-streaming-as-a-client-method-and-sse.md) | Streaming as a client method next to chat, Server-Sent Events to the UI | Accepted |

Template: [template.md](template.md)
