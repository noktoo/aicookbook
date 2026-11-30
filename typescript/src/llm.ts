// Minimal provider abstraction: one method that returns schema-conform JSON.
import Anthropic from "@anthropic-ai/sdk";
import OpenAI from "openai";
import type { Json } from "./assets.js";

export interface LlmClient {
  completeJson(system: string, user: string, schemaName: string, schema: Json): Promise<Json>;
}

export class LlmError extends Error {}

export const DEFAULT_MODELS = { anthropic: "claude-sonnet-5-5", openai: "gpt-5.4-mini" } as const;

/** Claude via the Messages API with native structured outputs (output_config.format). */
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
      throw new LlmError(`${schemaName}: stop_reason=${response.stop_reason}`);
    }
    const text = response.content.find((block) => block.type === "text");
    if (!text || text.type !== "text") throw new LlmError(`${schemaName}: no text block in response`);
    return JSON.parse(text.text) as Json;
  }
}

/** OpenAI via the Responses API with strict JSON schema output. */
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
}

/** Replays canned responses by schema name. An array is replayed item by item. */
export class MockClient implements LlmClient {
  readonly calls: { schemaName: string; system: string; user: string }[] = [];
  private readonly queues: Map<string, unknown[]>;

  constructor(responses: Record<string, unknown>) {
    this.queues = new Map(
      Object.entries(responses).map(([name, value]) => [name, Array.isArray(value) ? [...value] : [value]]),
    );
  }

  async completeJson(system: string, user: string, schemaName: string): Promise<Json> {
    this.calls.push({ schemaName, system, user });
    const queue = this.queues.get(schemaName);
    if (!queue?.length) throw new LlmError(`mock: no (more) responses for schema '${schemaName}'`);
    return structuredClone(queue.shift()) as Json;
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
