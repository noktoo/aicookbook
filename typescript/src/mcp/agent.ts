// MCP agent: discover tools from an MCP server and bridge them into the chat tool loop. Spec: recipes/mcp/agent
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StdioClientTransport } from "@modelcontextprotocol/sdk/client/stdio.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import type { Transport } from "@modelcontextprotocol/sdk/shared/transport.js";
import { Recipe, type Json } from "../assets.js";
import type { LlmClient, Message, ToolDefinition } from "../llm.js";
import { createSupportServer } from "./supportServer.js";

const recipe = new Recipe("mcp/agent");

/** SDK-generated schemas differ; normalise to what both providers' strict modes accept. */
export function strictSchema(schema: Json): Json {
  const properties = Object.fromEntries(
    Object.entries((schema.properties ?? {}) as Record<string, Json>).map(([name, definition]) => {
      const { title: _title, ...rest } = definition;
      return [name, rest];
    }),
  );
  return { type: "object", properties, required: Object.keys(properties), additionalProperties: false };
}

/** MCP_SERVER_COMMAND (any language, over stdio) or the in-process TypeScript support server. */
async function connectTransport(): Promise<Transport> {
  const command = process.env.MCP_SERVER_COMMAND;
  if (command) {
    const [program, ...args] = command.split(/\s+/).filter(Boolean);
    return new StdioClientTransport({ command: program!, args });
  }
  const [clientSide, serverSide] = InMemoryTransport.createLinkedPair();
  await createSupportServer().connect(serverSide);
  return clientSide;
}

function parse(result: Record<string, unknown>): Json {
  const blocks = (result.content ?? []) as { type: string; text?: string }[];
  const text = blocks.find((b) => b.type === "text")?.text ?? "";
  if (result.isError === true) return { error: text };
  try {
    const parsed: unknown = JSON.parse(text);
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? (parsed as Json) : { result: parsed };
  } catch {
    return { text };
  }
}

export interface McpAgentResult {
  status: "answered" | "max_steps_reached";
  answer: string | null;
  steps: number;
  tools: string[];
  tool_calls: { name: string; arguments: Json; result: Json }[];
}

export async function run(llm: LlmClient, input: { question: string }): Promise<McpAgentResult> {
  const client = new Client({ name: "cookbook-mcp-agent", version: "1.0.0" });
  await client.connect(await connectTransport());
  try {
    const listed = (await client.listTools()).tools;
    const tools: ToolDefinition[] = listed.map((t) => ({
      name: t.name,
      description: t.description ?? "",
      input_schema: strictSchema(t.inputSchema as Json),
    }));
    const known = new Set(tools.map((t) => t.name));
    const system = recipe.prompt("system");
    const maxSteps = recipe.config<{ max_steps: number }>().max_steps;
    const messages: Message[] = [{ role: "user", content: input.question }];
    const executed: McpAgentResult["tool_calls"] = [];
    const base = { tools: [...known].sort(), tool_calls: executed };

    for (let step = 1; step <= maxSteps; step++) {
      const turn = await llm.chat(system, messages, tools);
      if (!turn.tool_calls.length) return { status: "answered", answer: turn.text, steps: step, ...base };
      messages.push({ role: "assistant", content: turn.text, tool_calls: turn.tool_calls });
      for (const call of turn.tool_calls) {
        const result = known.has(call.name)
          ? parse(await client.callTool({ name: call.name, arguments: call.arguments }))
          : { error: `unknown tool: ${call.name}` };
        console.info(`mcp ${call.name}(${JSON.stringify(call.arguments)}) -> ${JSON.stringify(result)}`);
        executed.push({ name: call.name, arguments: call.arguments, result });
        messages.push({ role: "tool", tool_call_id: call.id, content: JSON.stringify(result) });
      }
    }
    return { status: "max_steps_reached", answer: null, steps: maxSteps, ...base };
  } finally {
    await client.close(); // lifecycle: always close the session (and a stdio child process)
  }
}
