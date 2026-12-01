// Building block 04 · Validation: structured output plus semantic checks in code. Spec: recipes/building-blocks/04-validation
import { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";
import { ask } from "../workflows/structured.js";

const recipe = new Recipe("building-blocks/04-validation");

interface Config {
  max_attempts: number;
  min_priority: number;
  max_priority: number;
}
export interface TaskResult {
  task: string;
  completed: boolean;
  priority: number;
}
export interface ValidationResult {
  status: "valid" | "invalid";
  attempts: number;
  result: TaskResult;
  errors: string[];
}

/** What the schema cannot express: non-empty text and value ranges. */
export function validate(result: TaskResult, config: Config): string[] {
  const errors: string[] = [];
  if (!result.task.trim()) errors.push("task must not be empty");
  if (result.priority < config.min_priority || result.priority > config.max_priority) {
    errors.push(`priority must be between ${config.min_priority} and ${config.max_priority} (got ${result.priority})`);
  }
  return errors;
}

export async function run(llm: LlmClient, input: { input: string }): Promise<ValidationResult> {
  const config = recipe.config<Config>();
  const system = recipe.prompt("system");
  let user = input.input;
  let result!: TaskResult;
  let errors: string[] = [];

  for (let attempt = 1; attempt <= config.max_attempts; attempt++) {
    result = await ask<TaskResult>(llm, recipe, system, user, "task_result");
    errors = validate(result, config);
    if (!errors.length) return { status: "valid", attempts: attempt, result, errors: [] };
    // Repair: same input, plus what was wrong
    user = recipe.prompt("retry.user", { input: input.input, errors: errors.join("; ") });
  }
  return { status: "invalid", attempts: config.max_attempts, result, errors };
}
