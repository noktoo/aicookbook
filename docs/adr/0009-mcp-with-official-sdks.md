# 0009: MCP with the official SDKs, idiomatic servers, stdio as the common transport

- Status: Accepted
- Date: 2026-11-30

## Context

The MCP recipes need a server and a client in four languages. The value of MCP is interoperability: a client in one language uses a server in another. The SDKs define tools differently (Python decorators with type hints, TypeScript Zod shapes, C# attributes, Java builders with explicit JSON Schema) and offer different in-process options.

## Decision

- Use the **official MCP SDK** per language (Python `mcp` 2.x, TypeScript `@modelcontextprotocol/sdk`, C# `ModelContextProtocol`, Java `io.modelcontextprotocol.sdk:mcp`) with its session-based client/server API.
- Define server tools **idiomatically** in each SDK, not from a shared `tools.json`. The spec in `recipes/mcp/support-server/README.md` fixes names, descriptions, parameters and result shape, and the fixtures check them through a real client connection.
- **stdio** is the common transport for interop (`MCP_SERVER_COMMAND`). Tests use in-process connections where the SDK offers them, and a stdio subprocess otherwise.
- The agent **normalises** discovered input schemas to the strict subset (ADR 0003) before passing them to the LLM.

## Alternatives considered

- **Generating servers from a shared tool definition**: maximum uniformity, but it would hide how each SDK is meant to be used, which is the point of a cookbook.
- **Streamable HTTP for everything**: closer to production for shared servers, but it needs a web stack per language and ports in CI. stdio is enough to show the protocol and interop. HTTP is a later extension.
- **The SDKs' own LLM integrations** (e.g. `McpClientTool` as `AIFunction` in .NET): convenient, but they bypass the neutral `chat` loop (ADR 0008).

## Consequences

- Each server looks natural in its language, and interop is tested in CI (Python agent ↔ TypeScript server).
- Schema differences between SDKs are real (titles, `additionalProperties`). The agent's normalisation is required and tested.
- MCP SDKs move quickly (new spec revisions, major versions). Dependabot and the quarterly review track them.
