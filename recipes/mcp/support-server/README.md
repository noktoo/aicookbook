# MCP support server

An MCP server named `support-server` (version from `config.json`) with two read-only tools over local data. Each language defines the tools the **idiomatic way of its SDK** (decorators, Zod, attributes, builders). Names, descriptions, parameters and results are identical, so any client sees the same server.

| Tool | Description (exact) | Parameters | Result (JSON text content) |
|------|---------------------|------------|----------------------------|
| `get_order_status` | `Look up the current status of an order by its ID (format like A-1001).` | `order_id: string` (required) | the record from `data/orders.json`, or `{"error": "order not found: <id>"}` |
| `search_faq` | `Search the shop FAQ (returns, shipping, payment, refunds, warranty).` | `query: string` (required) | `{"results": [{"question", "answer"}]}` |

`search_faq` scoring, identical in every language:

1. Tokens = lowercase `[a-z0-9]+` runs with at least `config.min_token_length` characters.
2. Score of an FAQ entry = number of **distinct** query tokens that occur among the tokens of `question + " " + answer`.
3. Keep entries with score > 0, sort by score descending and then by original order, and return at most `config.max_faq_results`.

Results are returned as **one text content block containing JSON**, so every client can parse them the same way.

Run it over stdio (for an MCP client or the MCP Inspector):

```bash
uv run --project python python -m cookbook.mcp.support_server
npx --prefix typescript tsx typescript/src/mcp/supportServer.ts
dotnet run --project csharp/src/Cookbook -- mcp-server
java -cp <classpath> cookbook.mcp.SupportServer
```

`fixtures/cases.json` lists the expected tool list and call results. Every language tests its server against it through a real MCP client connection.
