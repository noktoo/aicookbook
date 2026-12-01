// Usage capture per provider call, cost estimation and the listener hook.
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import Anthropic from "@anthropic-ai/sdk";
import { describe, expect, it } from "vitest";
import { AnthropicClient, OllamaClient } from "../src/llm.js";
import { UsageMeter, addListener, costUsd, loadPricing, removeListener, type LlmCall } from "../src/telemetry.js";

const SCHEMA = {
  type: "object",
  properties: { ok: { type: "boolean" } },
  required: ["ok"],
  additionalProperties: false,
};

describe("telemetry", () => {
  it("records usage and cost for a provider call", async () => {
    const server = createServer((_, res) => {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(
        JSON.stringify({
          id: "msg_1",
          type: "message",
          role: "assistant",
          model: "claude-sonnet-5-5",
          content: [{ type: "text", text: '{"ok": true}' }],
          stop_reason: "end_turn",
          stop_sequence: null,
          usage: { input_tokens: 1200, output_tokens: 300 },
        }),
      );
    });
    await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
    const meter = new UsageMeter();
    addListener(meter.listener);
    try {
      const url = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
      await new AnthropicClient(undefined, new Anthropic({ apiKey: "test", baseURL: url, maxRetries: 0 })).completeJson(
        "s",
        "u",
        "probe",
        SCHEMA,
      );
    } finally {
      removeListener(meter.listener);
      server.close();
    }
    expect(meter.calls).toHaveLength(1);
    expect(meter.calls[0]).toMatchObject({
      provider: "anthropic",
      model: "claude-sonnet-5-5",
      operation: "chat",
      schema_name: "probe",
      input_tokens: 1200,
      output_tokens: 300,
      error: null,
    });
    const summary = meter.summary();
    expect(summary.by_model["anthropic/claude-sonnet-5-5"]!.cost_usd).toBeCloseTo(
      (1200 * 2 + 300 * 10) / 1_000_000,
      12,
    );
  });

  it("records failed calls with their error code", async () => {
    const meter = new UsageMeter();
    addListener(meter.listener);
    try {
      await new OllamaClient(undefined, "http://127.0.0.1:9")
        .completeJson("s", "u", "probe", SCHEMA)
        .catch(() => undefined);
    } finally {
      removeListener(meter.listener);
    }
    expect(meter.calls[0]!.error).toBe("unreachable");
  });

  it("prices wildcards and leaves unknown models open", () => {
    const pricing = loadPricing();
    const call = (provider: string, model: string, input: number | null): LlmCall => ({
      provider,
      model,
      operation: "chat",
      schema_name: null,
      input_tokens: input,
      output_tokens: input,
      duration_ms: 0,
      error: null,
    });
    expect(costUsd(call("ollama", "qwen3:8b", 5000), pricing)).toBe(0);
    expect(costUsd(call("openai", "some-future-model", 10), pricing)).toBeNull();
    expect(costUsd(call("openai", "gpt-5.4-mini", null), pricing)).toBeNull();
  });
});
