// Minimal provider abstraction (see docs/porting-guide.md):
//   completeJson(system, user, schemaName, schema) -> one call with native structured output
//   chat(system, messages, tools?)                 -> multi-turn conversation with optional tool use
import Anthropic from "@anthropic-ai/sdk";
import OpenAI from "openai";
import type { Json } from "./assets.js";

export interface ToolCall { id: string; name: string; arguments: Json }
export type Message =
  | { role: "user" | "assistant"; content: string }
  | { role: "assistant"; content: string | null; tool_calls: ToolCall[] }
  | { role: "tool"; tool_call_id: string; content: string };
export interface Turn { text: string | null; tool_calls: ToolCall[] }
export interface ToolDefinition { name: string; description: string; input_schema: Json }

export interface LlmClient {
  completeJson(system: string, user: string, schemaName: string, schema: Json): Promise<Json>;
  chat(system: string, messages: Message[], tools?: ToolDefinition[]): Promise<Turn>;
}

export const RETRYABLE_CODES = new Set(["overloaded", "rate_limited", "timeout"]);

/** The provider failed or did not return a usable answer. `retryable` marks transient errors. */
export class LlmError extends Error {
  constructor(message: string, readonly code = "llm_error", readonly retryable = false) {
    super(message);
  }
}

export const DEFAULT_MODELS = { anthropic: "claude-sonnet-5-5", openai: "gpt-5.4-mini" } as const;

const hasToolCalls = (m: Message): m is Extract<Message, { tool_calls: ToolCall[] }> =>
  "tool_calls" in m && m.tool_calls.length > 0;

/** Claude via the Messages API: native structured outputs (output_config.format) and tool use. */
export class AnthropicClient implements LlmClient {
  constructor(
    private readonly model: string = DEFAULT_MODELS.anthropic,
    private readonly client: Anthropic = new Anthropic(), // reads ANTHROPIC_API_KEY
    private readonly maxTokens = 8192,
  ) {}

  async completeJson(system: string, user: string, schemaName: string, schema: Json): Promise<Json> {
    console.info(`anthropic ${this.model} -> ${schemaName}`);
    const response = await this.client.messages.create({
      model: this.model,
      max_tokens: this.maxTokens,
      system,
      messages: [{ role: "user", content: user }],
      output_config: { format: { type: "json_schema", schema } },
    });
    if (response.stop_reason === "max_tokens" || response.stop_reason === "refusal") {
      throw new LlmError(`${schemaName}: stop_reason=${response.stop_reason}`, response.stop_reason);
    }
    const text = response.content.find((block) => block.type === "text");
    if (!text || text.type !== "text") throw new LlmError(`${schemaName}: no text block in response`);
    return JSON.parse(text.text) as Json;
  }

  async chat(system: string, messages: Message[], tools?: ToolDefinition[]): Promise<Turn> {
    console.info(`anthropic ${this.model} -> chat (${messages.length} messages)`);
    const response = await this.client.messages.create({
      model: this.model,
      max_tokens: this.maxTokens,
      system,
      messages: toAnthropic(messages),
      ...(tools?.length
        ? { tools: tools.map((t) => ({ name: t.name, description: t.description, input_schema: t.input_schema as Anthropic.Tool.InputSchema })) }
        : {}),
    });
    if (response.stop_reason === "max_tokens" || response.stop_reason === "refusal") {
      throw new LlmError(`chat: stop_reason=${response.stop_reason}`, response.stop_reason);
    }
    const texts: string[] = [];
    const toolCalls: ToolCall[] = [];
    for (const block of response.content) {
      if (block.type === "text") texts.push(block.text);
      if (block.type === "tool_use") toolCalls.push({ id: block.id, name: block.name, arguments: block.input as Json });
    }
    return { text: texts.length ? texts.join("") : null, tool_calls: toolCalls };
  }
}

/** Neutral messages -> Anthropic: tool calls become tool_use blocks, consecutive tool results share one user turn. */
function toAnthropic(messages: Message[]): Anthropic.MessageParam[] {
  const out: Anthropic.MessageParam[] = [];
  for (const m of messages) {
    if (m.role === "tool") {
      const block: Anthropic.ToolResultBlockParam = { type: "tool_result", tool_use_id: m.tool_call_id, content: m.content };
      const last = out.at(-1);
      if (last?.role === "user" && Array.isArray(last.content)) last.content.push(block);
      else out.push({ role: "user", content: [block] });
    } else if (hasToolCalls(m)) {
      out.push({
        role: "assistant",
        content: [
          ...(m.content ? [{ type: "text" as const, text: m.content }] : []),
          ...m.tool_calls.map((c) => ({ type: "tool_use" as const, id: c.id, name: c.name, input: c.arguments })),
        ],
      });
    } else {
      out.push({ role: m.role as "user" | "assistant", content: m.content ?? "" });
    }
  }
  return out;
}

/** OpenAI via the Responses API: strict JSON schema output and function calling. */
export class OpenAIClient implements LlmClient {
  constructor(
    private readonly model: string = DEFAULT_MODELS.openai,
    private readonly client: OpenAI = new OpenAI(), // reads OPENAI_API_KEY
  ) {}

  async completeJson(system: string, user: string, schemaName: string, schema: Json): Promise<Json> {
    console.info(`openai ${this.model} -> ${schemaName}`);
    const response = await this.client.responses.create({
      model: this.model,
      instructions: system,
      input: user,
      text: { format: { type: "json_schema", name: schemaName, schema, strict: true } },
    });
    if (!response.output_text) throw new LlmError(`${schemaName}: empty output (status=${response.status})`);
    return JSON.parse(response.output_text) as Json;
  }

  async chat(system: string, messages: Message[], tools?: ToolDefinition[]): Promise<Turn> {
    console.info(`openai ${this.model} -> chat (${messages.length} messages)`);
    const response = await this.client.responses.create({
      model: this.model,
      instructions: system,
      input: toOpenAI(messages),
      ...(tools?.length
        ? {
            tools: tools.map((t) => ({
              type: "function" as const, name: t.name, description: t.description, parameters: t.input_schema, strict: true,
            })),
          }
        : {}),
    });
    const toolCalls: ToolCall[] = [];
    for (const item of response.output) {
      if (item.type === "function_call") {
        toolCalls.push({ id: item.call_id, name: item.name, arguments: JSON.parse(item.arguments) as Json });
      }
    }
    return { text: response.output_text || null, tool_calls: toolCalls };
  }
}

/** Neutral messages -> Responses API input items (function_call / function_call_output). */
function toOpenAI(messages: Message[]): OpenAI.Responses.ResponseInputItem[] {
  const out: OpenAI.Responses.ResponseInputItem[] = [];
  for (const m of messages) {
    if (m.role === "tool") {
      out.push({ type: "function_call_output", call_id: m.tool_call_id, output: m.content });
    } else if (hasToolCalls(m)) {
      if (m.content) out.push({ role: "assistant", content: m.content });
      for (const c of m.tool_calls) {
        out.push({ type: "function_call", call_id: c.id, name: c.name, arguments: JSON.stringify(c.arguments) });
      }
    } else {
      out.push({ role: m.role as "user" | "assistant", content: m.content ?? "" });
    }
  }
  return out;
}

/**
 * Replays canned responses: by schema name for completeJson, under "chat" for chat.
 * An array is replayed item by item. An item { "$error": code } throws LlmError(code);
 * overloaded, rate_limited and timeout are retryable.
 */
export class MockClient implements LlmClient {
  readonly calls: { schemaName: string; system: string; user: string; messages?: Message[] }[] = [];
  private readonly queues: Map<string, unknown[]>;

  constructor(responses: Record<string, unknown>) {
    this.queues = new Map(
      Object.entries(responses).map(([name, value]) => [name, Array.isArray(value) ? [...value] : [value]]),
    );
  }

  private next<T>(key: string): T {
    const queue = this.queues.get(key);
    if (!queue?.length) throw new LlmError(`mock: no (more) responses for '${key}'`);
    const item = structuredClone(queue.shift()) as Record<string, unknown>;
    if (item && typeof item === "object" && "$error" in item) {
      const code = String(item.$error);
      throw new LlmError(`mock error: ${code}`, code, RETRYABLE_CODES.has(code));
    }
    return item as T;
  }

  async completeJson(system: string, user: string, schemaName: string): Promise<Json> {
    this.calls.push({ schemaName, system, user });
    return this.next<Json>(schemaName);
  }

  async chat(system: string, messages: Message[]): Promise<Turn> {
    this.calls.push({ schemaName: "chat", system, user: JSON.stringify(messages), messages: structuredClone(messages) });
    return this.next<Turn>("chat");
  }
}

export function createClient(
  provider = process.env.LLM_PROVIDER ?? "anthropic",
  model = process.env.LLM_MODEL,
): LlmClient {
  switch (provider.toLowerCase()) {
    case "anthropic":
      return new AnthropicClient(model);
    case "openai":
      return new OpenAIClient(model);
    default:
      throw new Error(`Unknown LLM_PROVIDER '${provider}' (use anthropic or openai; mock is for tests)`);
  }
}
