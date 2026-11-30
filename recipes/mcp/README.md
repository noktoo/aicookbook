# MCP · Model Context Protocol

Adapted from [daveebbelaar/ai-cookbook · mcp/crash-course](https://github.com/daveebbelaar/ai-cookbook/tree/main/mcp/crash-course), with the official MCP SDKs for Python, TypeScript, C# and Java.

## What MCP adds to tool use

In [building block 03](../building-blocks/03-tools), the tools live **inside** the application: definitions in `tools.json`, implementation in the same process. MCP moves tools into a separate **server** that any MCP-capable **client** can discover and call over a standard protocol (JSON-RPC).

```mermaid
graph LR
    subgraph Host application
        A[Agent loop] --> L[LLM]
        A --> C[MCP client]
    end
    C -- "stdio / Streamable HTTP" --> S[MCP server]
    S --> D[(Orders, FAQ)]
```

| | Function calling (block 03) | MCP |
|---|---|---|
| Tool definitions | in the app | provided by the server, discovered at runtime (`tools/list`) |
| Implementation | same process, same language | separate process, **any language** |
| Reuse | per app | one server for many hosts (your agent, Claude Desktop, IDEs …) |
| Cost | a function call | a protocol hop (process or network) |

MCP does **not** replace the LLM's tool calling. The agent still runs the same loop. Only the source and execution of the tools change.

## Recipes

| Recipe | What it shows |
|--------|---------------|
| [support-server](support-server) | An MCP server with two tools (`get_order_status`, `search_faq`), implemented idiomatically in each SDK |
| [agent](agent) | An agent that **discovers** tools from an MCP server and bridges them into the `chat` tool loop |

Because MCP is a protocol, the client of one language can use the server of another. Every agent implementation connects to a server given by `MCP_SERVER_COMMAND`, for example:

```bash
# TypeScript agent, Python server
MCP_SERVER_COMMAND="uv run --project python python -m cookbook.mcp.support_server" npm --prefix typescript run cookbook -- mcp-agent
```

Without `MCP_SERVER_COMMAND`, each language uses its own server (in-process where the SDK allows it).

## Transports and lifecycle

- **stdio**: the client starts the server as a subprocess and talks over stdin/stdout. Use it for local tools. The server must log to **stderr** only, because stdout carries the protocol.
- **Streamable HTTP**: the server runs as an HTTP service. Use it for shared or remote servers. SSE, which the original course uses, is deprecated in its favour.
- **Lifecycle**: connect → handshake / capability negotiation → `tools/list` → `tools/call` … → close. Always close sessions, because stdio servers are child processes.

## Security

- An MCP server is code with access to your data. Only connect to servers you trust, and pin their versions.
- Tool descriptions and tool results go into the prompt. Treat third-party servers as a source of **prompt injection** (tool poisoning).
- Remote servers need authentication (OAuth) and must validate `Host`/`Origin` to prevent DNS rebinding. Local HTTP servers should bind to `127.0.0.1` only.
- Apply least privilege on the server side. The client cannot restrict what a tool does.
