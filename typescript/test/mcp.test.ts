// The support server, tested through a real MCP client connection (in-memory and over stdio).
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StdioClientTransport } from "@modelcontextprotocol/sdk/client/stdio.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { describe, expect, it } from "vitest";
import { Recipe } from "../src/assets.js";
import { strictSchema } from "../src/mcp/agent.js";
import { createSupportServer } from "../src/mcp/supportServer.js";

interface ServerCase {
  id: string;
  list_tools?: string[];
  call?: { tool: string; arguments: Record<string, unknown> };
  expect?: unknown;
}
const cases = new Recipe("mcp/support-server").cases() as unknown as ServerCase[];

async function check(client: Client, c: ServerCase) {
  if (c.list_tools) {
    const tools = (await client.listTools()).tools;
    expect(tools.map((t) => t.name).sort()).toEqual(c.list_tools);
    for (const tool of tools) expect(tool.inputSchema.required?.length).toBeGreaterThan(0);
  } else {
    const result = await client.callTool({ name: c.call!.tool, arguments: c.call!.arguments });
    const [first] = result.content as { type: string; text: string }[];
    expect(JSON.parse(first!.text)).toEqual(c.expect);
  }
}

describe("support server", () => {
  for (const c of cases) {
    it(`${c.id} (in-memory)`, async () => {
      const [clientSide, serverSide] = InMemoryTransport.createLinkedPair();
      await createSupportServer().connect(serverSide);
      const client = new Client({ name: "test", version: "1.0.0" });
      await client.connect(clientSide);
      try {
        await check(client, c);
      } finally {
        await client.close();
      }
    });
  }

  it("works over stdio", async () => {
    const client = new Client({ name: "test", version: "1.0.0" });
    await client.connect(new StdioClientTransport({ command: "npx", args: ["tsx", "src/mcp/supportServer.ts"] }));
    try {
      for (const c of cases) await check(client, c);
    } finally {
      await client.close();
    }
  }, 30_000);

  it("normalises SDK schemas for strict mode", () => {
    expect(
      strictSchema({ type: "object", properties: { order_id: { type: "string", title: "x" } }, $schema: "y" }),
    ).toEqual({
      type: "object",
      properties: { order_id: { type: "string" } },
      required: ["order_id"],
      additionalProperties: false,
    });
  });
});
