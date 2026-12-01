// Checks the exact HTTP requests the provider adapters send, without network or API keys.
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import Anthropic from "@anthropic-ai/sdk";
import OpenAI from "openai";
import { describe, expect, it } from "vitest";
import { createServer as createNetServer } from "node:net";
import {
  AnthropicClient,
  LlmError,
  OllamaClient,
  OpenAIClient,
  type Message,
  type ToolDefinition,
} from "../src/llm.js";

const SCHEMA = {
  type: "object",
  properties: { ok: { type: "boolean", description: "ok" } },
  required: ["ok"],
  additionalProperties: false,
};

async function fakeApi(responseBody: unknown, contentType = "application/json") {
  const seen: { path: string; body: Record<string, unknown> }[] = [];
  const server = createServer(async (req, res) => {
    const chunks: Buffer[] = [];
    for await (const chunk of req) chunks.push(chunk as Buffer);
    seen.push({ path: req.url ?? "", body: JSON.parse(Buffer.concat(chunks).toString()) });
    res.writeHead(200, { "content-type": contentType });
    res.end(typeof responseBody === "string" ? responseBody : JSON.stringify(responseBody));
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const url = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  return { url, seen, close: () => server.close() };
}

describe("provider adapters", () => {
  it("anthropic uses native structured output", async () => {
    const api = await fakeApi({
      id: "msg_1",
      type: "message",
      role: "assistant",
      model: "claude-sonnet-5-5",
      content: [{ type: "text", text: '{"ok": true}' }],
      stop_reason: "end_turn",
      stop_sequence: null,
      usage: { input_tokens: 1, output_tokens: 1 },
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
      id: "resp_1",
      object: "response",
      created_at: 0,
      model: "gpt-5.4-mini",
      status: "completed",
      output: [
        {
          type: "message",
          id: "m1",
          role: "assistant",
          status: "completed",
          content: [{ type: "output_text", text: '{"ok": true}', annotations: [] }],
        },
      ],
      parallel_tool_calls: true,
      tool_choice: "auto",
      tools: [],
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

  const tools: ToolDefinition[] = [
    {
      name: "get_order_status",
      description: "Look up an order",
      input_schema: {
        type: "object",
        properties: { order_id: { type: "string" } },
        required: ["order_id"],
        additionalProperties: false,
      },
    },
  ];
  const conversation: Message[] = [
    { role: "user", content: "Where is A-1001?" },
    {
      role: "assistant",
      content: null,
      tool_calls: [{ id: "call_1", name: "get_order_status", arguments: { order_id: "A-1001" } }],
    },
    { role: "tool", tool_call_id: "call_1", content: '{"status":"shipped"}' },
  ];

  it("anthropic chat maps tools and tool results", async () => {
    const api = await fakeApi({
      id: "msg_2",
      type: "message",
      role: "assistant",
      model: "claude-sonnet-5-5",
      content: [
        { type: "text", text: "Checking." },
        { type: "tool_use", id: "toolu_9", name: "get_order_status", input: { order_id: "A-1002" } },
      ],
      stop_reason: "tool_use",
      stop_sequence: null,
      usage: { input_tokens: 1, output_tokens: 1 },
    });
    try {
      const llm = new AnthropicClient(undefined, new Anthropic({ apiKey: "test", baseURL: api.url, maxRetries: 0 }));
      expect(await llm.chat("sys", conversation, tools)).toEqual({
        text: "Checking.",
        tool_calls: [{ id: "toolu_9", name: "get_order_status", arguments: { order_id: "A-1002" } }],
      });
      expect(api.seen[0]!.body).toMatchObject({
        tools,
        messages: [
          { role: "user", content: "Where is A-1001?" },
          {
            role: "assistant",
            content: [{ type: "tool_use", id: "call_1", name: "get_order_status", input: { order_id: "A-1001" } }],
          },
          { role: "user", content: [{ type: "tool_result", tool_use_id: "call_1", content: '{"status":"shipped"}' }] },
        ],
      });
    } finally {
      api.close();
    }
  });

  it("openai chat maps function calls and outputs", async () => {
    const api = await fakeApi({
      id: "resp_2",
      object: "response",
      created_at: 0,
      model: "gpt-5.4-mini",
      status: "completed",
      output: [
        {
          type: "function_call",
          id: "fc_1",
          call_id: "call_9",
          name: "get_order_status",
          arguments: '{"order_id":"A-1002"}',
          status: "completed",
        },
      ],
      parallel_tool_calls: true,
      tool_choice: "auto",
      tools: [],
    });
    try {
      const llm = new OpenAIClient(undefined, new OpenAI({ apiKey: "test", baseURL: `${api.url}/v1`, maxRetries: 0 }));
      expect(await llm.chat("sys", conversation, tools)).toEqual({
        text: null,
        tool_calls: [{ id: "call_9", name: "get_order_status", arguments: { order_id: "A-1002" } }],
      });
      expect(api.seen[0]!.body).toMatchObject({
        instructions: "sys",
        tools: [
          {
            type: "function",
            name: "get_order_status",
            description: "Look up an order",
            parameters: tools[0]!.input_schema,
            strict: true,
          },
        ],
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

  it("ollama uses native /api/chat with a format schema", async () => {
    const api = await fakeApi({
      model: "qwen3:8b",
      message: { role: "assistant", content: '{"ok": true}' },
      done: true,
      done_reason: "stop",
    });
    try {
      const llm = new OllamaClient(undefined, api.url);
      expect(await llm.completeJson("sys", "hello", "probe", SCHEMA)).toEqual({ ok: true });
      expect(api.seen[0]!.path).toBe("/api/chat");
      expect(api.seen[0]!.body).toEqual({
        model: "qwen3:8b",
        stream: false,
        format: SCHEMA,
        messages: [
          { role: "system", content: "sys" },
          { role: "user", content: "hello" },
        ],
      });
    } finally {
      api.close();
    }
  });

  it("ollama chat maps tools and tool results", async () => {
    const api = await fakeApi({
      model: "qwen3:8b",
      done: true,
      done_reason: "stop",
      message: {
        role: "assistant",
        content: "",
        tool_calls: [{ function: { name: "get_order_status", arguments: { order_id: "A-1002" } } }],
      },
    });
    try {
      const llm = new OllamaClient(undefined, api.url.replace("http://", "")); // OLLAMA_HOST may come without a scheme
      const turn = await llm.chat("sys", conversation, tools);
      expect(turn).toEqual({
        text: null,
        tool_calls: [{ id: "ollama_call_1", name: "get_order_status", arguments: { order_id: "A-1002" } }],
      });
      const body = api.seen[0]!.body;
      expect(body.tools).toEqual([
        {
          type: "function",
          function: { name: "get_order_status", description: "Look up an order", parameters: tools[0]!.input_schema },
        },
      ]);
      expect(body.messages).toEqual([
        { role: "system", content: "sys" },
        { role: "user", content: "Where is A-1001?" },
        {
          role: "assistant",
          content: "",
          tool_calls: [{ function: { name: "get_order_status", arguments: { order_id: "A-1001" } } }],
        },
        { role: "tool", content: '{"status":"shipped"}', tool_name: "get_order_status" },
      ]);
    } finally {
      api.close();
    }
  });

  it("ollama unreachable is a clear error", async () => {
    const probe = createNetServer();
    await new Promise<void>((resolve) => probe.listen(0, "127.0.0.1", resolve));
    const port = (probe.address() as AddressInfo).port;
    await new Promise((resolve) => probe.close(resolve));
    const error = await new OllamaClient(undefined, `http://127.0.0.1:${port}`)
      .completeJson("sys", "hi", "probe", SCHEMA)
      .catch((e) => e);
    expect(error).toBeInstanceOf(LlmError);
    expect((error as LlmError).code).toBe("unreachable");
  });

  it("openai embeddings keep the input order", async () => {
    const api = await fakeApi({
      object: "list",
      model: "text-embedding-3-small",
      usage: { prompt_tokens: 2, total_tokens: 2 },
      data: [
        { object: "embedding", index: 1, embedding: [0, 1] },
        { object: "embedding", index: 0, embedding: [1, 0] },
      ],
    });
    try {
      const llm = new OpenAIClient(undefined, new OpenAI({ apiKey: "test", baseURL: `${api.url}/v1`, maxRetries: 0 }));
      expect(await llm.embed(["a", "b"])).toEqual([
        [1, 0],
        [0, 1],
      ]);
      expect(api.seen[0]!.path).toBe("/v1/embeddings");
      expect(api.seen[0]!.body).toMatchObject({ model: "text-embedding-3-small", input: ["a", "b"] });
    } finally {
      api.close();
    }
  });

  it("ollama embeddings use /api/embed", async () => {
    const api = await fakeApi({
      model: "embeddinggemma",
      embeddings: [
        [0.6, 0.8],
        [1, 0],
      ],
    });
    try {
      expect(await new OllamaClient(undefined, api.url).embed(["a", "b"])).toEqual([
        [0.6, 0.8],
        [1, 0],
      ]);
      expect(api.seen[0]!.path).toBe("/api/embed");
      expect(api.seen[0]!.body).toEqual({ model: "embeddinggemma", input: ["a", "b"] });
    } finally {
      api.close();
    }
  });

  const collect = async (deltas: AsyncIterable<string>) => {
    const out: string[] = [];
    for await (const d of deltas) out.push(d);
    return out;
  };
  const sse = (...events: [string, unknown][]) =>
    events.map(([name, data]) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`).join("");
  const hi: Message[] = [{ role: "user", content: "hi" }];

  it("anthropic streamText yields text deltas", async () => {
    const message = {
      id: "msg_1",
      type: "message",
      role: "assistant",
      model: "claude-sonnet-5-5",
      content: [],
      stop_reason: null,
      stop_sequence: null,
      usage: { input_tokens: 5, output_tokens: 1 },
    };
    const delta = (text: string) =>
      ["content_block_delta", { type: "content_block_delta", index: 0, delta: { type: "text_delta", text } }] as [
        string,
        unknown,
      ];
    const api = await fakeApi(
      sse(
        ["message_start", { type: "message_start", message }],
        ["content_block_start", { type: "content_block_start", index: 0, content_block: { type: "text", text: "" } }],
        delta("Hel"),
        delta("lo"),
        ["content_block_stop", { type: "content_block_stop", index: 0 }],
        [
          "message_delta",
          {
            type: "message_delta",
            delta: { stop_reason: "end_turn", stop_sequence: null },
            usage: { output_tokens: 2 },
          },
        ],
        ["message_stop", { type: "message_stop" }],
      ),
      "text/event-stream",
    );
    try {
      const llm = new AnthropicClient(undefined, new Anthropic({ apiKey: "test", baseURL: api.url, maxRetries: 0 }));
      expect(await collect(llm.streamText("sys", hi))).toEqual(["Hel", "lo"]);
      expect(api.seen[0]!.body).toMatchObject({ stream: true, system: "sys" });
    } finally {
      api.close();
    }
  });

  it("openai streamText yields output_text deltas", async () => {
    const base = { type: "response.output_text.delta", item_id: "m1", output_index: 0, content_index: 0, logprobs: [] };
    const api = await fakeApi(
      sse(
        ["response.output_text.delta", { ...base, delta: "Hel", sequence_number: 1 }],
        ["response.output_text.delta", { ...base, delta: "lo", sequence_number: 2 }],
        [
          "response.completed",
          {
            type: "response.completed",
            sequence_number: 3,
            response: {
              id: "resp_1",
              object: "response",
              created_at: 0,
              model: "gpt-5.4-mini",
              output: [],
              status: "completed",
              usage: { input_tokens: 3, output_tokens: 2, total_tokens: 5 },
            },
          },
        ],
      ),
      "text/event-stream",
    );
    try {
      const llm = new OpenAIClient(undefined, new OpenAI({ apiKey: "test", baseURL: `${api.url}/v1`, maxRetries: 0 }));
      expect(await collect(llm.streamText("sys", hi))).toEqual(["Hel", "lo"]);
      expect(api.seen[0]!.body).toMatchObject({ stream: true, instructions: "sys" });
    } finally {
      api.close();
    }
  });

  it("ollama streamText reads NDJSON", async () => {
    const lines = [
      { model: "qwen3:8b", message: { role: "assistant", content: "Hel" }, done: false },
      { model: "qwen3:8b", message: { role: "assistant", content: "lo" }, done: false },
      {
        model: "qwen3:8b",
        message: { role: "assistant", content: "" },
        done: true,
        prompt_eval_count: 4,
        eval_count: 2,
      },
    ];
    const api = await fakeApi(lines.map((l) => JSON.stringify(l) + "\n").join(""), "application/x-ndjson");
    try {
      expect(await collect(new OllamaClient(undefined, api.url).streamText("sys", hi))).toEqual(["Hel", "lo"]);
      expect(api.seen[0]!.path).toBe("/api/chat");
      expect(api.seen[0]!.body).toEqual({
        model: "qwen3:8b",
        stream: true,
        messages: [
          { role: "system", content: "sys" },
          { role: "user", content: "hi" },
        ],
      });
    } finally {
      api.close();
    }
  });
});
