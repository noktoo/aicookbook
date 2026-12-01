import type { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";

/** Typed helper: one structured LLM call using a schema from the recipe folder. */
export async function ask<T>(
  llm: LlmClient,
  recipe: Recipe,
  system: string,
  user: string,
  schemaName: string,
): Promise<T> {
  return (await llm.completeJson(system, user, schemaName, recipe.schema(schemaName))) as T;
}
