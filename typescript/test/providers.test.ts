// Checks the exact HTTP requests the provider adapters send, without network or API keys.
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import Anthropic from "@anthropic-ai/sdk";
import OpenAI from "openai";
import { describe, expect, it } from "vitest";
import { AnthropicClient, OpenAIClient, type Message, type ToolDefinition } from "../src/llm.js";

const SCHEMA = {
  type: "object",
  properties: { ok: { type: "boolean", description: "ok" } },
  required: ["ok"],
  additionalProperties: false,
};

async function fakeApi(responseBody: unknown) {
  const seen: { path: string; body: Record<string, unknown> }[] = [];
  const server = createServer(async (req, res) => {
    const chunks: Buffer[] = [];
    for await (const chunk of req) chunks.push(chunk as Buffer);
    seen.push({ path: req.url ?? "", body: JSON.parse(Buffer.concat(chunks).toString()) });
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify(responseBody));
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const url = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  return { url, seen, close: () => server.close() };
}

describe("provider adapters", () => {
  it("anthropic uses native structured output", async () => {
    const api = await fakeApi({
      id: "msg_1", type: "message", role: "assistant", model: "claude-sonnet-5-5",
      content: [{ type: "text", text: '{"ok": true}' }],
      stop_reason: "end_turn", stop_sequence: null, usage: { input_tokens: 1, output_tokens: 1 },
    });
    try {
      const llm = new AnthropicClient(undefined, new Anthropic({ apiKey: "test", baseURL: api.url, maxRetries: 0 }));
      expect(await llm.completeJson("sys", "hello", "probe", SCHEMA)).toEqual({ ok: true });
      expect(api.seen[0]!.path).toBe("/v1/messages");
      expect(api.seen[0]!.body).toMatchObject({
        system: "sys",
        messages: [{ role: "user", content: "hello" }],
        output_config: { format: { type: "json_schema", schema: SCHEMA } },
      });
    } finally {
      api.close();
    }
  });

  it("openai uses the Responses API with a strict schema", async () => {
    const api = await fakeApi({
      id: "resp_1", object: "response", created_at: 0, model: "gpt-5.4-mini", status: "completed",
      output: [{ type: "message", id: "m1", role: "assistant", status: "completed",
        content: [{ type: "output_text", text: '{"ok": true}', annotations: [] }] }],
      parallel_tool_calls: true, tool_choice: "auto", tools: [],
    });
    try {
      const llm = new OpenAIClient(undefined, new OpenAI({ apiKey: "test", baseURL: `${api.url}/v1`, maxRetries: 0 }));
      expect(await llm.completeJson("sys", "hello", "probe", SCHEMA)).toEqual({ ok: true });
      expect(api.seen[0]!.path).toBe("/v1/responses");
      expect(api.seen[0]!.body).toMatchObject({
        instructions: "sys",
        input: "hello",
        text: { format: { type: "json_schema", name: "probe", schema: SCHEMA, strict: true } },
      });
    } finally {
      api.close();
    }
  });

  const tools: ToolDefinition[] = [{ name: "get_order_status", description: "Look up an order", input_schema: {
    type: "object", properties: { order_id: { type: "string" } }, required: ["order_id"], additionalProperties: false } }];
  const conversation: Message[] = [
    { role: "user", content: "Where is A-1001?" },
    { role: "assistant", content: null, tool_calls: [{ id: "call_1", name: "get_order_status", arguments: { order_id: "A-1001" } }] },
    { role: "tool", tool_call_id: "call_1", content: '{"status":"shipped"}' },
  ];

  it("anthropic chat maps tools and tool results", async () => {
    const api = await fakeApi({
      id: "msg_2", type: "message", role: "assistant", model: "claude-sonnet-5-5",
      content: [{ type: "text", text: "Checking." }, { type: "tool_use", id: "toolu_9", name: "get_order_status", input: { order_id: "A-1002" } }],
      stop_reason: "tool_use", stop_sequence: null, usage: { input_tokens: 1, output_tokens: 1 },
    });
    try {
      const llm = new AnthropicClient(undefined, new Anthropic({ apiKey: "test", baseURL: api.url, maxRetries: 0 }));
      expect(await llm.chat("sys", conversation, tools)).toEqual({
        text: "Checking.", tool_calls: [{ id: "toolu_9", name: "get_order_status", arguments: { order_id: "A-1002" } }],
      });
      expect(api.seen[0]!.body).toMatchObject({
        tools,
        messages: [
          { role: "user", content: "Where is A-1001?" },
          { role: "assistant", content: [{ type: "tool_use", id: "call_1", name: "get_order_status", input: { order_id: "A-1001" } }] },
          { role: "user", content: [{ type: "tool_result", tool_use_id: "call_1", content: '{"status":"shipped"}' }] },
        ],
      });
    } finally {
      api.close();
    }
  });

  it("openai chat maps function calls and outputs", async () => {
    const api = await fakeApi({
      id: "resp_2", object: "response", created_at: 0, model: "gpt-5.4-mini", status: "completed",
      output: [{ type: "function_call", id: "fc_1", call_id: "call_9", name: "get_order_status", arguments: '{"order_id":"A-1002"}', status: "completed" }],
      parallel_tool_calls: true, tool_choice: "auto", tools: [],
    });
    try {
      const llm = new OpenAIClient(undefined, new OpenAI({ apiKey: "test", baseURL: `${api.url}/v1`, maxRetries: 0 }));
      expect(await llm.chat("sys", conversation, tools)).toEqual({
        text: null, tool_calls: [{ id: "call_9", name: "get_order_status", arguments: { order_id: "A-1002" } }],
      });
      expect(api.seen[0]!.body).toMatchObject({
        instructions: "sys",
        tools: [{ type: "function", name: "get_order_status", description: "Look up an order", parameters: tools[0]!.input_schema, strict: true }],
        input: [
          { role: "user", content: "Where is A-1001?" },
          { type: "function_call", call_id: "call_1", name: "get_order_status", arguments: '{"order_id":"A-1001"}' },
          { type: "function_call_output", call_id: "call_1", output: '{"status":"shipped"}' },
        ],
      });
    } finally {
      api.close();
    }
  });
});
