// MCP support server: two read-only tools over local data. Spec: recipes/mcp/support-server
// Run over stdio:  npx tsx src/mcp/supportServer.ts
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { z } from "zod";
import { Recipe, type Json } from "../assets.js";

const recipe = new Recipe("mcp/support-server");
const config = recipe.config<{ name: string; version: string; max_faq_results: number; min_token_length: number }>();

const tokens = (text: string) =>
  new Set((text.toLowerCase().match(/[a-z0-9]+/g) ?? []).filter((t) => t.length >= config.min_token_length));

// Results are one text block with JSON, so every client parses them the same way
const json = (value: unknown) => ({ content: [{ type: "text" as const, text: JSON.stringify(value) }] });

export function createSupportServer(): McpServer {
  const server = new McpServer({ name: config.name, version: config.version });

  server.registerTool(
    "get_order_status",
    {
      description: "Look up the current status of an order by its ID (format like A-1001).",
      inputSchema: { order_id: z.string() },
    },
    async ({ order_id }) => {
      const order = recipe.json<Json[]>("data/orders.json").find((o) => o.order_id === order_id);
      return json(order ?? { error: `order not found: ${order_id}` });
    },
  );

  server.registerTool(
    "search_faq",
    {
      description: "Search the shop FAQ (returns, shipping, payment, refunds, warranty).",
      inputSchema: { query: z.string() },
    },
    async ({ query }) => {
      const queryTokens = tokens(query);
      const ranked = recipe
        .json<{ question: string; answer: string }[]>("data/faq.json")
        .map((entry, index) => {
          const entryTokens = tokens(`${entry.question} ${entry.answer}`);
          return { entry, index, score: [...queryTokens].filter((t) => entryTokens.has(t)).length };
        })
        .filter((s) => s.score > 0)
        .sort((a, b) => b.score - a.score || a.index - b.index)
        .slice(0, config.max_faq_results);
      return json({ results: ranked.map((s) => s.entry) });
    },
  );

  return server;
}

if (import.meta.url === `file://${process.argv[1]}`) {
  // Logs must go to stderr: stdout carries the protocol
  await createSupportServer().connect(new StdioServerTransport());
  console.error("support-server running on stdio");
}
