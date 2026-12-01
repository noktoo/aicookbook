// Batch APIs (Anthropic Message Batches, OpenAI Batch) against a local fake: request shape, polling, result mapping.
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import Anthropic from "@anthropic-ai/sdk";
import OpenAI from "openai";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { AnthropicClient, MockClient, OpenAIClient, type BatchRequest } from "../src/llm.js";

const SCHEMA = {
  type: "object",
  properties: { ok: { type: "boolean" } },
  required: ["ok"],
  additionalProperties: false,
};
const REQUESTS: BatchRequest[] = [
  { id: "a", system: "sys", user: "first", schema_name: "probe", schema: SCHEMA },
  { id: "b", system: "sys", user: "second", schema_name: "probe", schema: SCHEMA },
];

type Value = unknown | ((base: string) => unknown);

async function routes(table: Record<string, Value>) {
  const seen: { key: string; body: string }[] = [];
  let base = "";
  const server = createServer(async (req, res) => {
    const chunks: Buffer[] = [];
    for await (const chunk of req) chunks.push(chunk as Buffer);
    const key = `${req.method} ${(req.url ?? "").split("?")[0]}`;
    seen.push({ key, body: Buffer.concat(chunks).toString() });
    const entry = table[key];
    const value = typeof entry === "function" ? (entry as (b: string) => unknown)(base) : entry;
    if (typeof value === "string") {
      res.writeHead(200, { "content-type": "application/octet-stream" });
      res.end(value);
    } else {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify(value));
    }
  });
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  return { base, seen, close: () => server.close() };
}

const message = (text: string) => ({
  id: "msg",
  type: "message",
  role: "assistant",
  model: "claude-sonnet-5-5",
  content: [{ type: "text", text }],
  stop_reason: "end_turn",
  stop_sequence: null,
  usage: { input_tokens: 10, output_tokens: 5, cache_read_input_tokens: 100, cache_creation_input_tokens: 0 },
});

describe("batch APIs", () => {
  beforeEach(() => void (process.env.BATCH_POLL_SECONDS = "0"));
  afterEach(() => void delete process.env.BATCH_POLL_SECONDS);

  it("anthropic: polls until ended and maps results by custom_id", async () => {
    const batch = (status: string, base: string) => ({
      id: "msgbatch_1",
      type: "message_batch",
      processing_status: status,
      request_counts: { processing: 0, succeeded: 1, errored: 1, canceled: 0, expired: 0 },
      created_at: "2026-12-01T00:00:00Z",
      expires_at: "2026-12-02T00:00:00Z",
      ended_at: null,
      cancel_initiated_at: null,
      archived_at: null,
      results_url: status === "ended" ? `${base}/v1/messages/batches/msgbatch_1/results` : null,
    });
    const results = [
      {
        custom_id: "r1",
        result: { type: "errored", error: { type: "error", error: { type: "overloaded_error", message: "x" } } },
      },
      { custom_id: "r0", result: { type: "succeeded", message: message('{"ok": true}') } },
    ];
    const api = await routes({
      "POST /v1/messages/batches": (base: string) => batch("in_progress", base),
      "GET /v1/messages/batches/msgbatch_1": (base: string) => batch("ended", base),
      "GET /v1/messages/batches/msgbatch_1/results": results.map((r) => JSON.stringify(r)).join("\n"),
    });
    try {
      const llm = new AnthropicClient(undefined, new Anthropic({ apiKey: "t", baseURL: api.base, maxRetries: 0 }));
      expect(await llm.completeJsonBatch(REQUESTS)).toEqual([
        { id: "a", value: { ok: true }, error: null },
        { id: "b", value: null, error: "errored" },
      ]);
      const created = JSON.parse(api.seen[0]!.body).requests;
      expect(created.map((r: { custom_id: string }) => r.custom_id)).toEqual(["r0", "r1"]);
      expect(created[1].params.messages).toEqual([{ role: "user", content: "second" }]);
    } finally {
      api.close();
    }
  });

  it("openai: uploads JSONL, polls the batch and reads the output file", async () => {
    const batch = (status: string) => ({
      id: "batch_1",
      object: "batch",
      endpoint: "/v1/responses",
      input_file_id: "file_in",
      completion_window: "24h",
      status,
      created_at: 0,
      output_file_id: status === "completed" ? "file_out" : null,
      error_file_id: null,
    });
    const line = (id: string, text: string) =>
      JSON.stringify({
        id: "x",
        custom_id: id,
        error: null,
        response: {
          status_code: 200,
          body: {
            output: [{ type: "message", content: [{ type: "output_text", text }] }],
            usage: { input_tokens: 20, output_tokens: 3, input_tokens_details: { cached_tokens: 8 } },
          },
        },
      });
    const api = await routes({
      "POST /v1/files": {
        id: "file_in",
        object: "file",
        bytes: 1,
        created_at: 0,
        filename: "batch.jsonl",
        purpose: "batch",
      },
      "POST /v1/batches": batch("validating"),
      "GET /v1/batches/batch_1": batch("completed"),
      "GET /v1/files/file_out/content": `${line("r1", '{"ok": false}')}\n${line("r0", '{"ok": true}')}`,
    });
    try {
      const llm = new OpenAIClient(undefined, new OpenAI({ apiKey: "t", baseURL: `${api.base}/v1`, maxRetries: 0 }));
      expect(await llm.completeJsonBatch(REQUESTS)).toEqual([
        { id: "a", value: { ok: true }, error: null },
        { id: "b", value: { ok: false }, error: null },
      ]);
      expect(api.seen[0]!.body).toContain('"custom_id":"r0"');
      expect(JSON.parse(api.seen[1]!.body)).toEqual({
        input_file_id: "file_in",
        endpoint: "/v1/responses",
        completion_window: "24h",
      });
    } finally {
      api.close();
    }
  });

  it("mock: replays request by request", async () => {
    const llm = new MockClient({ probe: [{ ok: true }, { $error: "overloaded" }] });
    expect(await llm.completeJsonBatch(REQUESTS)).toEqual([
      { id: "a", value: { ok: true }, error: null },
      { id: "b", value: null, error: "overloaded" },
    ]);
  });
});
