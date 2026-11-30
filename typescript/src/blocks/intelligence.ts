// Building block 01 · Intelligence: one plain LLM call. Spec: recipes/building-blocks/01-intelligence
import { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";

const recipe = new Recipe("building-blocks/01-intelligence");

export async function run(llm: LlmClient, input: { prompt: string }): Promise<{ answer: string | null }> {
  const turn = await llm.chat(recipe.prompt("system"), [{ role: "user", content: input.prompt }]);
  return { answer: turn.text };
}
