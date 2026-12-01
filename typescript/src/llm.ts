// Minimal provider abstraction (see docs/porting-guide.md):
//   completeJson(system, user, schemaName, schema) -> one call with native structured output
//   chat(system, messages, tools?)                 -> multi-turn conversation with optional tool use
import Anthropic from "@anthropic-ai/sdk";
import OpenAI, { toFile } from "openai";
import type { Json } from "./assets.js";
import { observe, observeStream, type Usage } from "./telemetry.js";
import { fnv1a32, tokenize } from "./text.js";

export interface ToolCall {
  id: string;
  name: string;
  arguments: Json;
}
export type Message =
  | { role: "user" | "assistant"; content: string }
  | { role: "assistant"; content: string | null; tool_calls: ToolCall[] }
  | { role: "tool"; tool_call_id: string; content: string };
export interface Turn {
  text: string | null;
  tool_calls: ToolCall[];
}
export interface ToolDefinition {
  name: string;
  description: string;
  input_schema: Json;
}

export interface LlmClient {
  completeJson(system: string, user: string, schemaName: string, schema: Json): Promise<Json>;
  chat(system: string, messages: Message[], tools?: ToolDefinition[]): Promise<Turn>;
  embed(texts: string[]): Promise<number[][]>;
  /** The answer as text deltas, without tools. */
  streamText(system: string, messages: Message[]): AsyncIterable<string>;
  /** Many independent completeJson calls through the provider's batch API (cheaper, results within 24 h). */
  completeJsonBatch(requests: BatchRequest[]): Promise<BatchItem[]>;
}

export interface BatchRequest {
  id: string;
  system: string;
  user: string;
  schema_name: string;
  schema: Json;
}
/** In request order; value or error code (errored, expired, canceled, llm_error, missing, …). */
export interface BatchItem {
  id: string;
  value: Json | null;
  error: string | null;
}

/** completeJsonBatch for providers without a batch API (Ollama, mock): one call after the other. */
export async function sequentialBatch(llm: LlmClient, requests: BatchRequest[]): Promise<BatchItem[]> {
  const out: BatchItem[] = [];
  for (const r of requests) {
    try {
      out.push({ id: r.id, value: await llm.completeJson(r.system, r.user, r.schema_name, r.schema), error: null });
    } catch (e) {
      if (!(e instanceof LlmError)) throw e;
      out.push({ id: r.id, value: null, error: e.code });
    }
  }
  return out;
}

/** BATCH_POLL_SECONDS (default 10) and BATCH_TIMEOUT_SECONDS (default 24 h, the providers' window). */
const batchTiming = () => ({
  pollMs: Number(process.env.BATCH_POLL_SECONDS ?? 10) * 1000,
  timeoutMs: Number(process.env.BATCH_TIMEOUT_SECONDS ?? 86400) * 1000,
});
const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));
const parseOrError = (text: string | undefined): Omit<BatchItem, "id"> =>
  text ? { value: JSON.parse(text) as Json, error: null } : { value: null, error: "llm_error" };

export interface Embedder {
  embed(texts: string[]): Promise<number[][]>;
}

export const RETRYABLE_CODES = new Set(["overloaded", "rate_limited", "timeout"]);

/** The provider failed or did not return a usable answer. `retryable` marks transient errors. */
export class LlmError extends Error {
  constructor(
    message: string,
    readonly code = "llm_error",
    readonly retryable = false,
  ) {
    super(message);
  }
}

export const DEFAULT_MODELS = { anthropic: "claude-sonnet-5-5", openai: "gpt-5.4-mini", ollama: "qwen3:8b" } as const;
export const DEFAULT_OLLAMA_HOST = "http://localhost:11434";
export const DEFAULT_EMBEDDING_MODELS = { openai: "text-embedding-3-small", ollama: "embeddinggemma" } as const;
export const HASH_EMBEDDING_DIM = 256;

const hasToolCalls = (m: Message): m is Extract<Message, { tool_calls: ToolCall[] }> =>
  "tool_calls" in m && m.tool_calls.length > 0;

/** Claude via the Messages API: native structured outputs (output_config.format) and tool use. */
export class AnthropicClient implements LlmClient {
  constructor(
    private readonly model: string = DEFAULT_MODELS.anthropic,
    private readonly client: Anthropic = new Anthropic(), // reads ANTHROPIC_API_KEY
    private readonly maxTokens = 8192,
  ) {}

  /** Anthropic has no embeddings API; the factory pairs it with another embedder. */
  async embed(): Promise<number[][]> {
    throw new LlmError(
      "Anthropic has no embeddings API: set EMBEDDING_PROVIDER=openai, ollama or hash",
      "embeddings_unsupported",
    );
  }

  async completeJson(system: string, user: string, schemaName: string, schema: Json): Promise<Json> {
    console.info(`anthropic ${this.model} -> ${schemaName}`);
    const response = await observe("anthropic", this.model, "chat", schemaName, async (usage) => {
      const r = await this.client.messages.create({
        model: this.model,
        max_tokens: this.maxTokens,
        system,
        messages: [{ role: "user", content: user }],
        output_config: { format: { type: "json_schema", schema } },
        ...anthropicCache(),
      });
      usage.set(...anthropicUsage(r.usage));
      return r;
    });
    if (response.stop_reason === "max_tokens" || response.stop_reason === "refusal") {
      throw new LlmError(`${schemaName}: stop_reason=${response.stop_reason}`, response.stop_reason);
    }
    const text = response.content.find((block) => block.type === "text");
    if (!text || text.type !== "text") throw new LlmError(`${schemaName}: no text block in response`);
    return JSON.parse(text.text) as Json;
  }

  /** Message Batches API: one batch, polled until it has ended, results matched by custom_id (r0, r1, ...). */
  async completeJsonBatch(requests: BatchRequest[]): Promise<BatchItem[]> {
    const { pollMs, timeoutMs } = batchTiming();
    const schemaName = requests[0]?.schema_name ?? "";
    console.info(`anthropic ${this.model} -> batch of ${requests.length} (${schemaName})`);
    const byId = await observe("anthropic", this.model, "chat", `batch:${schemaName}`, async (usage) => {
      let batch = await this.client.messages.batches.create({
        requests: requests.map((r, i) => ({
          custom_id: `r${i}`,
          params: {
            model: this.model,
            max_tokens: this.maxTokens,
            system: r.system,
            messages: [{ role: "user" as const, content: r.user }],
            output_config: { format: { type: "json_schema" as const, schema: r.schema } },
            ...anthropicCache(),
          },
        })),
      });
      const deadline = Date.now() + timeoutMs;
      while (batch.processing_status !== "ended") {
        if (Date.now() > deadline) throw new LlmError(`batch ${batch.id} did not end in time`, "timeout");
        await sleep(pollMs);
        batch = await this.client.messages.batches.retrieve(batch.id);
      }
      const found = new Map<string, Omit<BatchItem, "id">>();
      const totals = [0, 0, 0, 0];
      for await (const item of await this.client.messages.batches.results(batch.id)) {
        if (item.result.type !== "succeeded") {
          found.set(item.custom_id, { value: null, error: item.result.type });
          continue;
        }
        anthropicUsage(item.result.message.usage).forEach((v, k) => (totals[k]! += v));
        const text = item.result.message.content.find((b) => b.type === "text");
        found.set(item.custom_id, parseOrError(text?.type === "text" ? text.text : undefined));
      }
      usage.set(totals[0], totals[1], totals[2], totals[3]);
      return found;
    });
    return requests.map((r, i) => ({ id: r.id, ...(byId.get(`r${i}`) ?? { value: null, error: "missing" }) }));
  }

  async chat(system: string, messages: Message[], tools?: ToolDefinition[]): Promise<Turn> {
    console.info(`anthropic ${this.model} -> chat (${messages.length} messages)`);
    const response = await observe("anthropic", this.model, "chat", null, async (usage) => {
      const r = await this.client.messages.create({
        model: this.model,
        max_tokens: this.maxTokens,
        system,
        messages: toAnthropic(messages),
        ...(tools?.length
          ? {
              tools: tools.map((t) => ({
                name: t.name,
                description: t.description,
                input_schema: t.input_schema as Anthropic.Tool.InputSchema,
              })),
            }
          : {}),
        ...anthropicCache(),
      });
      usage.set(...anthropicUsage(r.usage));
      return r;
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

  streamText(system: string, messages: Message[]): AsyncIterable<string> {
    console.info(`anthropic ${this.model} -> stream (${messages.length} messages)`);
    const { client, model, maxTokens } = this;
    return observeStream("anthropic", model, async function* (usage) {
      const stream = client.messages.stream({
        model,
        max_tokens: maxTokens,
        system,
        messages: toAnthropic(messages),
        ...anthropicCache(),
      });
      let start: Anthropic.Usage | undefined;
      for await (const event of stream) {
        if (event.type === "message_start") start = event.message.usage;
        else if (event.type === "content_block_delta" && event.delta.type === "text_delta") yield event.delta.text;
        else if (event.type === "message_delta" && start) {
          usage.set(...anthropicUsage({ ...start, output_tokens: event.usage.output_tokens }));
        }
      }
    });
  }
}

/** PROMPT_CACHE=off disables explicit prompt caching (Anthropic); on by default. */
export const promptCacheEnabled = () =>
  !["off", "false", "0"].includes((process.env.PROMPT_CACHE ?? "on").toLowerCase());

/**
 * Automatic caching: one top-level marker, the API caches up to the last cacheable block and moves it forward as the
 * conversation grows. Prompts below the model's minimum (e.g. 512 tokens) are simply not cached.
 */
const anthropicCache = (): { cache_control?: Anthropic.CacheControlEphemeral } =>
  promptCacheEnabled() ? { cache_control: { type: "ephemeral" } } : {};

/** Anthropic's input_tokens excludes cache reads and writes; the neutral total includes them. */
function anthropicUsage(u: Anthropic.Usage): [number, number, number, number] {
  const read = u.cache_read_input_tokens ?? 0;
  const write = u.cache_creation_input_tokens ?? 0;
  return [u.input_tokens + read + write, u.output_tokens, read, write];
}

/** OpenAI caches long prompt prefixes automatically; cached_tokens is part of input_tokens. */
function openAIUsage(u: OpenAI.Responses.ResponseUsage | undefined): [number?, number?, number?] {
  return u ? [u.input_tokens, u.output_tokens, u.input_tokens_details?.cached_tokens] : [];
}

/** Neutral messages -> Anthropic: tool calls become tool_use blocks, consecutive tool results share one user turn. */
function toAnthropic(messages: Message[]): Anthropic.MessageParam[] {
  const out: Anthropic.MessageParam[] = [];
  for (const m of messages) {
    if (m.role === "tool") {
      const block: Anthropic.ToolResultBlockParam = {
        type: "tool_result",
        tool_use_id: m.tool_call_id,
        content: m.content,
      };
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
    private readonly embeddingModel: string = process.env.EMBEDDING_MODEL || DEFAULT_EMBEDDING_MODELS.openai,
  ) {}

  async embed(texts: string[]): Promise<number[][]> {
    console.info(`openai ${this.embeddingModel} -> embed (${texts.length} texts)`);
    const response = await observe("openai", this.embeddingModel, "embeddings", null, async (usage) => {
      const r = await this.client.embeddings.create({ model: this.embeddingModel, input: texts });
      usage.set(r.usage?.prompt_tokens, 0);
      return r;
    });
    return [...response.data].sort((a, b) => a.index - b.index).map((d) => d.embedding);
  }

  async completeJson(system: string, user: string, schemaName: string, schema: Json): Promise<Json> {
    console.info(`openai ${this.model} -> ${schemaName}`);
    const response = await observe("openai", this.model, "chat", schemaName, async (usage) => {
      const r = await this.client.responses.create({
        model: this.model,
        instructions: system,
        input: user,
        text: { format: { type: "json_schema", name: schemaName, schema, strict: true } },
      });
      usage.set(...openAIUsage(r.usage));
      return r;
    });
    if (!response.output_text) throw new LlmError(`${schemaName}: empty output (status=${response.status})`);
    return JSON.parse(response.output_text) as Json;
  }

  /** Batch API: a JSONL file of /v1/responses requests, one batch, polled, output file matched by custom_id. */
  async completeJsonBatch(requests: BatchRequest[]): Promise<BatchItem[]> {
    const { pollMs, timeoutMs } = batchTiming();
    const schemaName = requests[0]?.schema_name ?? "";
    console.info(`openai ${this.model} -> batch of ${requests.length} (${schemaName})`);
    const jsonl = requests
      .map((r, i) =>
        JSON.stringify({
          custom_id: `r${i}`,
          method: "POST",
          url: "/v1/responses",
          body: {
            model: this.model,
            instructions: r.system,
            input: r.user,
            text: { format: { type: "json_schema", name: r.schema_name, schema: r.schema, strict: true } },
          },
        }),
      )
      .join("\n");
    let status = "";
    const byId = await observe("openai", this.model, "chat", `batch:${schemaName}`, async (usage) => {
      const upload = await this.client.files.create({
        file: await toFile(Buffer.from(jsonl), "batch.jsonl"),
        purpose: "batch",
      });
      let batch = await this.client.batches.create({
        input_file_id: upload.id,
        endpoint: "/v1/responses",
        completion_window: "24h",
      });
      const deadline = Date.now() + timeoutMs;
      while (!["completed", "failed", "expired", "cancelled"].includes(batch.status)) {
        if (Date.now() > deadline) throw new LlmError(`batch ${batch.id} did not finish in time`, "timeout");
        await sleep(pollMs);
        batch = await this.client.batches.retrieve(batch.id);
      }
      status = batch.status;
      const found = new Map<string, Omit<BatchItem, "id">>();
      let [input, output, cached] = [0, 0, 0];
      for (const fileId of [batch.output_file_id, batch.error_file_id]) {
        if (!fileId) continue;
        for (const line of (await (await this.client.files.content(fileId)).text()).split("\n")) {
          if (!line.trim()) continue;
          const item = JSON.parse(line) as {
            custom_id: string;
            error?: unknown;
            response?: { status_code: number; body?: OpenAIBatchBody };
          };
          const body = item.response?.body;
          if (item.error || item.response?.status_code !== 200 || !body) {
            found.set(item.custom_id, { value: null, error: "errored" });
            continue;
          }
          input += body.usage?.input_tokens ?? 0;
          output += body.usage?.output_tokens ?? 0;
          cached += body.usage?.input_tokens_details?.cached_tokens ?? 0;
          const text = (body.output ?? [])
            .filter((o) => o.type === "message")
            .flatMap((o) => o.content ?? [])
            .filter((c) => c.type === "output_text")
            .map((c) => c.text ?? "")
            .join("");
          found.set(item.custom_id, parseOrError(text));
        }
      }
      usage.set(input, output, cached);
      return found;
    });
    const fallback = status === "completed" ? "missing" : status;
    return requests.map((r, i) => ({ id: r.id, ...(byId.get(`r${i}`) ?? { value: null, error: fallback }) }));
  }

  async chat(system: string, messages: Message[], tools?: ToolDefinition[]): Promise<Turn> {
    console.info(`openai ${this.model} -> chat (${messages.length} messages)`);
    const response = await observe("openai", this.model, "chat", null, async (usage) => {
      const r = await this.client.responses.create({
        model: this.model,
        instructions: system,
        input: toOpenAI(messages),
        ...(tools?.length
          ? {
              tools: tools.map((t) => ({
                type: "function" as const,
                name: t.name,
                description: t.description,
                parameters: t.input_schema,
                strict: true,
              })),
            }
          : {}),
      });
      usage.set(...openAIUsage(r.usage));
      return r;
    });
    const toolCalls: ToolCall[] = [];
    for (const item of response.output) {
      if (item.type === "function_call") {
        toolCalls.push({ id: item.call_id, name: item.name, arguments: JSON.parse(item.arguments) as Json });
      }
    }
    return { text: response.output_text || null, tool_calls: toolCalls };
  }

  streamText(system: string, messages: Message[]): AsyncIterable<string> {
    console.info(`openai ${this.model} -> stream (${messages.length} messages)`);
    const { client, model } = this;
    return observeStream("openai", model, async function* (usage) {
      const stream = await client.responses.create({
        model,
        instructions: system,
        input: toOpenAI(messages),
        stream: true,
      });
      for await (const event of stream) {
        if (event.type === "response.output_text.delta") yield event.delta;
        else if (event.type === "response.completed") usage.set(...openAIUsage(event.response.usage));
      }
    });
  }
}

/** The raw /v1/responses body inside a batch output line. */
interface OpenAIBatchBody {
  output?: { type: string; content?: { type: string; text?: string }[] }[];
  usage?: { input_tokens?: number; output_tokens?: number; input_tokens_details?: { cached_tokens?: number } };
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

/** Local models via Ollama's native /api/chat: JSON schema in `format`, function tools. Plain HTTP, no SDK. */
export class OllamaClient implements LlmClient {
  private readonly host: string;
  private readonly apiKey = process.env.OLLAMA_API_KEY; // only for ollama.com, a local server needs none
  // OLLAMA_THINK: unset = model default, true/false, or a model-defined level such as "low"
  private readonly think = ollamaThink(process.env.OLLAMA_THINK);
  private callIds = 0;

  constructor(
    private readonly model: string = DEFAULT_MODELS.ollama,
    host: string = process.env.OLLAMA_HOST || DEFAULT_OLLAMA_HOST,
    private readonly timeoutMs = 300_000,
    private readonly embeddingModel: string = process.env.EMBEDDING_MODEL || DEFAULT_EMBEDDING_MODELS.ollama,
  ) {
    const trimmed = host.replace(/\/+$/, "");
    this.host = /^https?:\/\//.test(trimmed) ? trimmed : `http://${trimmed}`;
  }

  async completeJson(system: string, user: string, schemaName: string, schema: Json): Promise<Json> {
    console.info(`ollama ${this.model} -> ${schemaName}`);
    const message = await observe("ollama", this.model, "chat", schemaName, (usage) =>
      this.post(
        {
          model: this.model,
          messages: [
            { role: "system", content: system },
            { role: "user", content: user },
          ],
          format: schema,
          stream: false,
        },
        schemaName,
        usage,
      ),
    );
    if (!message.content) throw new LlmError(`${schemaName}: empty output`);
    try {
      return JSON.parse(message.content) as Json;
    } catch {
      throw new LlmError(`${schemaName}: output is not JSON`);
    }
  }

  /** No batch API; local models cost nothing per token anyway. */
  completeJsonBatch(requests: BatchRequest[]): Promise<BatchItem[]> {
    return sequentialBatch(this, requests);
  }

  async chat(system: string, messages: Message[], tools?: ToolDefinition[]): Promise<Turn> {
    console.info(`ollama ${this.model} -> chat (${messages.length} messages)`);
    const body: Json = {
      model: this.model,
      messages: [{ role: "system", content: system }, ...toOllama(messages)],
      stream: false,
    };
    if (tools?.length) {
      body.tools = tools.map((t) => ({
        type: "function",
        function: { name: t.name, description: t.description, parameters: t.input_schema },
      }));
    }
    const message = await observe("ollama", this.model, "chat", null, (usage) => this.post(body, "chat", usage));
    // Ollama's tool calls carry no id; the neutral format needs one to pair results with calls
    const toolCalls: ToolCall[] = (message.tool_calls ?? []).map((call) => {
      const args = call.function.arguments ?? {};
      return {
        id: `ollama_call_${++this.callIds}`,
        name: call.function.name,
        arguments: (typeof args === "string" ? JSON.parse(args) : args) as Json,
      };
    });
    return { text: message.content || null, tool_calls: toolCalls };
  }

  streamText(system: string, messages: Message[]): AsyncIterable<string> {
    console.info(`ollama ${this.model} -> stream (${messages.length} messages)`);
    const body: Json = {
      model: this.model,
      messages: [{ role: "system", content: system }, ...toOllama(messages)],
      stream: true,
    };
    if (this.think !== undefined) body.think = this.think;
    const open = () => this.open("/api/chat", body, "stream");
    return observeStream("ollama", this.model, async function* (usage) {
      const response = await open();
      // NDJSON: one JSON object per line, the last one has done: true and the token counts
      const decoder = new TextDecoder();
      let buffer = "";
      const handle = function* (line: string): Generator<string> {
        if (!line.trim()) return;
        const chunk = JSON.parse(line) as {
          error?: string;
          done?: boolean;
          message?: { content?: string };
          prompt_eval_count?: number;
          eval_count?: number;
        };
        if (chunk.error) throw new LlmError(`Ollama: ${chunk.error}`, "stream_error");
        if (chunk.message?.content) yield chunk.message.content;
        if (chunk.done) usage.set(chunk.prompt_eval_count, chunk.eval_count);
      };
      for await (const bytes of response.body as unknown as AsyncIterable<Uint8Array>) {
        buffer += decoder.decode(bytes, { stream: true });
        let newline: number;
        while ((newline = buffer.indexOf("\n")) >= 0) {
          yield* handle(buffer.slice(0, newline));
          buffer = buffer.slice(newline + 1);
        }
      }
      yield* handle(buffer + decoder.decode());
    });
  }

  async embed(texts: string[]): Promise<number[][]> {
    console.info(`ollama ${this.embeddingModel} -> embed (${texts.length} texts)`);
    const payload = await observe("ollama", this.embeddingModel, "embeddings", null, async (usage) => {
      const p = (await this.request("/api/embed", { model: this.embeddingModel, input: texts }, "embed")) as {
        embeddings?: number[][];
        prompt_eval_count?: number;
      };
      usage.set(p.prompt_eval_count, 0);
      return p;
    });
    return payload.embeddings ?? [];
  }

  private async post(body: Json, what: string, usage: Usage): Promise<OllamaMessage> {
    if (this.think !== undefined) body.think = this.think;
    const payload = (await this.request("/api/chat", body, what)) as {
      message?: OllamaMessage;
      done_reason?: string;
      prompt_eval_count?: number;
      eval_count?: number;
    };
    usage.set(payload.prompt_eval_count, payload.eval_count);
    if (payload.done_reason === "length") throw new LlmError(`${what}: output hit the length limit`, "max_tokens");
    return payload.message ?? {};
  }

  private async request(path: string, body: Json, what: string): Promise<unknown> {
    return JSON.parse(await (await this.open(path, body, what)).text()) as unknown;
  }

  /** POST and return the response once the status is OK; HTTP and connection errors become LlmError. */
  private async open(path: string, body: Json, what: string): Promise<Response> {
    const headers: Record<string, string> = { "content-type": "application/json" };
    if (this.apiKey) headers.authorization = `Bearer ${this.apiKey}`;
    let response: Response;
    try {
      response = await fetch(`${this.host}${path}`, {
        method: "POST",
        headers,
        body: JSON.stringify(body),
        signal: AbortSignal.timeout(this.timeoutMs),
      });
    } catch (e) {
      const name = (e as Error).name;
      if (name === "TimeoutError" || name === "AbortError") {
        throw new LlmError(`${what}: Ollama timed out after ${this.timeoutMs / 1000}s`, "timeout", true);
      }
      throw new LlmError(`Ollama not reachable at ${this.host} (is \`ollama serve\` running?)`, "unreachable");
    }
    if (!response.ok) {
      throw ollamaHttpError(
        response.status,
        await response.text(),
        path === "/api/embed" ? this.embeddingModel : this.model,
      );
    }
    return response;
  }
}

interface OllamaMessage {
  content?: string;
  tool_calls?: { function: { name: string; arguments?: Json | string } }[];
}

function ollamaThink(value: string | undefined): boolean | string | undefined {
  if (!value) return undefined;
  const lower = value.toLowerCase();
  return lower === "true" ? true : lower === "false" ? false : value;
}

function ollamaHttpError(status: number, text: string, model: string): LlmError {
  let detail = text;
  try {
    detail = (JSON.parse(text) as { error?: string }).error ?? text;
  } catch {
    // not JSON: keep the raw text
  }
  if (status === 404) return new LlmError(`Ollama: ${detail} (try \`ollama pull ${model}\`)`, "model_not_found");
  if (status === 429) return new LlmError(`Ollama: ${detail}`, "rate_limited", true);
  if (status >= 500) return new LlmError(`Ollama: ${detail}`, "overloaded", true);
  return new LlmError(`Ollama: HTTP ${status}: ${detail}`, `http_${status}`);
}

/** Neutral messages -> Ollama: tool calls as { function: { name, arguments } }, tool results carry the tool's name. */
function toOllama(messages: Message[]): Json[] {
  const out: Json[] = [];
  let names = new Map<string, string>();
  for (const m of messages) {
    if (m.role === "tool") {
      out.push({ role: "tool", content: m.content, tool_name: names.get(m.tool_call_id) ?? "" });
    } else if (hasToolCalls(m)) {
      names = new Map(m.tool_calls.map((c) => [c.id, c.name]));
      out.push({
        role: "assistant",
        content: m.content ?? "",
        tool_calls: m.tool_calls.map((c) => ({ function: { name: c.name, arguments: c.arguments } })),
      });
    } else {
      out.push({ role: m.role, content: m.content ?? "" });
    }
  }
  return out;
}

/**
 * Deterministic, offline embeddings: feature hashing of tokens. Not semantic; for tests and offline demos.
 * Each token is hashed with FNV-1a 32; index = h % dim, sign = -1 if bit 16 of h is set, else +1. L2-normalised.
 */
export class HashEmbedder implements Embedder {
  constructor(private readonly dim = HASH_EMBEDDING_DIM) {}

  async embed(texts: string[]): Promise<number[][]> {
    return texts.map((text) => {
      const v = Array.from({ length: this.dim }, () => 0);
      for (const token of tokenize(text)) {
        const h = fnv1a32(token);
        v[h % this.dim]! += (h >>> 16) & 1 ? -1 : 1;
      }
      const norm = Math.sqrt(v.reduce((sum, x) => sum + x * x, 0));
      return norm ? v.map((x) => x / norm) : v;
    });
  }
}

/** Chat and structured output from one provider, embeddings from another (created on first use). */
export class WithEmbeddings implements LlmClient {
  private embedder?: Embedder;

  constructor(
    private readonly llm: LlmClient,
    private readonly makeEmbedder: () => Embedder,
  ) {}

  completeJson(system: string, user: string, schemaName: string, schema: Json): Promise<Json> {
    return this.llm.completeJson(system, user, schemaName, schema);
  }

  chat(system: string, messages: Message[], tools?: ToolDefinition[]): Promise<Turn> {
    return this.llm.chat(system, messages, tools);
  }

  streamText(system: string, messages: Message[]): AsyncIterable<string> {
    return this.llm.streamText(system, messages);
  }

  completeJsonBatch(requests: BatchRequest[]): Promise<BatchItem[]> {
    return this.llm.completeJsonBatch(requests);
  }

  embed(texts: string[]): Promise<number[][]> {
    this.embedder ??= this.makeEmbedder();
    return this.embedder.embed(texts);
  }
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

  /** Replays like completeJson, request by request (so batch and non-batch runs share fixtures). */
  completeJsonBatch(requests: BatchRequest[]): Promise<BatchItem[]> {
    return sequentialBatch(this, requests);
  }

  async chat(system: string, messages: Message[]): Promise<Turn> {
    this.calls.push({
      schemaName: "chat",
      system,
      user: JSON.stringify(messages),
      messages: structuredClone(messages),
    });
    return this.next<Turn>("chat");
  }

  /** Replays mock.stream: one array of text chunks per call. */
  async *streamText(system: string, messages: Message[]): AsyncIterable<string> {
    this.calls.push({
      schemaName: "stream",
      system,
      user: JSON.stringify(messages),
      messages: structuredClone(messages),
    });
    yield* this.next<string[]>("stream");
  }

  /** Always the hash embedder: fixtures stay small and deterministic. */
  async embed(texts: string[]): Promise<number[][]> {
    this.calls.push({ schemaName: "embed", system: "", user: JSON.stringify(texts) });
    return new HashEmbedder().embed(texts);
  }
}

/** EMBEDDING_PROVIDER: openai | ollama | hash. EMBEDDING_MODEL overrides the model. */
export function createEmbedder(provider: string): Embedder {
  switch (provider.toLowerCase()) {
    case "openai":
      return new OpenAIClient();
    case "ollama":
      return new OllamaClient();
    case "hash":
      return new HashEmbedder();
    default:
      throw new Error(`Unknown EMBEDDING_PROVIDER '${provider}' (use openai, ollama or hash)`);
  }
}

export function createClient(
  provider = process.env.LLM_PROVIDER ?? "anthropic",
  model = process.env.LLM_MODEL,
): LlmClient {
  const name = provider.toLowerCase();
  let client: LlmClient;
  switch (name) {
    case "anthropic":
      client = new AnthropicClient(model);
      break;
    case "openai":
      client = new OpenAIClient(model);
      break;
    case "ollama":
      client = new OllamaClient(model);
      break;
    default:
      throw new Error(`Unknown LLM_PROVIDER '${provider}' (use anthropic, openai or ollama; mock is for tests)`);
  }
  // Embeddings: EMBEDDING_PROVIDER if set, else the chat provider; Anthropic has none, so it falls back to OpenAI
  const embeddingProvider = (process.env.EMBEDDING_PROVIDER || (name === "anthropic" ? "openai" : name)).toLowerCase();
  return embeddingProvider === name ? client : new WithEmbeddings(client, () => createEmbedder(embeddingProvider));
}
