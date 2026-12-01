// 03 · Parallelization: independent guardrails run concurrently. Spec: recipes/workflows/03-parallelization
import { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";
import { ask } from "./structured.js";
import type { CalendarValidation, ParallelizationResult, SecurityCheck } from "./types.js";

const recipe = new Recipe("workflows/03-parallelization");

export interface ParallelizationInput {
  user_input: string;
}

export async function run(llm: LlmClient, input: ParallelizationInput): Promise<ParallelizationResult> {
  const check = <T>(name: string) => ask<T>(llm, recipe, recipe.prompt(`${name}.system`), input.user_input, name);

  // Both checks are independent: total latency ~ the slower one, not the sum
  const [calendar, security] = await Promise.all([
    check<CalendarValidation>("calendar_validation"),
    check<SecurityCheck>("security_check"),
  ]);

  const valid =
    calendar.is_calendar_request &&
    calendar.confidence_score >= recipe.config<{ confidence_threshold: number }>().confidence_threshold &&
    security.is_safe;
  if (!valid) console.warn("validation failed", { calendar, security });
  return { valid, calendar, security };
}
