# MCP agent

The tool loop from [building block 03](../../building-blocks/03-tools), but the tools come from an MCP server: discovered at startup and executed by the server.

```mermaid
graph LR
    S[Connect + handshake] --> T[tools/list]
    T --> D[Tool definitions for the LLM]
    D --> L[LLM chat]
    L -->|tool calls| X[tools/call on the MCP server]
    X --> L
    L -->|text| A[Answer]
```

| Step | What |
|------|------|
| 1 | Connect to the server (`MCP_SERVER_COMMAND` over stdio, otherwise the own-language support server) |
| 2 | `tools/list` → convert each tool into a `chat` tool definition and **normalise the schema** (see below) |
| 3 | Loop up to `config.max_steps`: `chat(system, messages, tools)`. For each tool call, `tools/call` it on the server and parse the first text content as JSON (otherwise `{"text": "<text>"}`). If the server reports `isError` → `{"error": "<text>"}`. If the tool is not in the discovered list → `{"error": "unknown tool: <name>"}` without calling the server |
| 4 | Close the session, also on errors |

**Schema normalisation:** MCP SDKs generate input schemas differently (e.g. `title` fields, missing `additionalProperties`). OpenAI's strict mode needs `additionalProperties: false` and all properties in `required`. So the agent keeps `type`, `properties` (each without `title`) and `required` = all property names, and sets `additionalProperties: false`.

Input `{ "question": "string" }` → result
`{ "status": "answered | max_steps_reached", "answer", "steps", "tools": ["discovered tool names, sorted"], "tool_calls": [{ "name", "arguments", "result" }] }`.

## Production notes

- **Allow-list tools** per use case. Don't hand every tool a server exposes to the model.
- Treat tool descriptions **and** results from third-party servers as untrusted input (prompt injection via tool poisoning).
- Reuse one session for many requests. Starting a stdio server per question is fine for a demo, not for traffic.
- Set timeouts for `tools/call` and treat server errors as tool results, so the model can recover.
- Log which server and tool version answered. Servers can change their tool list at runtime (`listChanged`).
