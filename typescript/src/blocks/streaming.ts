// Building block 08 · Streaming: the answer as text deltas. Spec: recipes/building-blocks/08-streaming
import { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";

const recipe = new Recipe("building-blocks/08-streaming");

/** The deltas, for callers that forward them (SSE, a terminal). */
export function stream(llm: LlmClient, input: { prompt: string }): AsyncIterable<string> {
  return llm.streamText(recipe.prompt("system"), [{ role: "user", content: input.prompt }]);
}

export async function run(
  llm: LlmClient,
  input: { prompt: string },
  onDelta?: (delta: string) => void,
): Promise<{ answer: string; chunks: number }> {
  const parts: string[] = [];
  for await (const delta of stream(llm, input)) {
    parts.push(delta);
    onDelta?.(delta);
  }
  return { answer: parts.join(""), chunks: parts.length };
}
