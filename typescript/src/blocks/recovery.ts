// Building block 06 · Recovery: retry transient errors, degrade or fall back. Spec: recipes/building-blocks/06-recovery
import { setTimeout as sleep } from "node:timers/promises";
import { Recipe } from "../assets.js";
import { LlmError, type LlmClient } from "../llm.js";
import { ask } from "../workflows/structured.js";

const recipe = new Recipe("building-blocks/06-recovery");

interface Config {
  max_attempts: number;
  backoff_ms: number;
  fallback_message: string;
}
interface UserInfo {
  name: string;
  email: string;
  age: number | null;
}
export interface RecoveryResult {
  status: "ok" | "degraded" | "fallback";
  attempts: number;
  message: string;
  data: UserInfo | null;
  errors: string[];
}

export async function run(llm: LlmClient, input: { text: string }): Promise<RecoveryResult> {
  const config = recipe.config<Config>();
  const errors: string[] = [];

  for (let attempt = 1; ; attempt++) {
    let data: UserInfo;
    try {
      data = await ask<UserInfo>(llm, recipe, recipe.prompt("system"), input.text, "user_info");
    } catch (error) {
      const llmError = error instanceof LlmError ? error : new LlmError(String(error));
      errors.push(llmError.code);
      if (!llmError.retryable || attempt === config.max_attempts) {
        console.warn(`giving up after ${attempt} attempt(s): ${llmError.code}`);
        return { status: "fallback", attempts: attempt, message: config.fallback_message, data: null, errors };
      }
      const delay = config.backoff_ms * 2 ** (attempt - 1);
      console.info(`retryable error ${llmError.code}, retrying in ${delay}ms`);
      await sleep(delay);
      continue;
    }

    // Success, but optional data may be missing: degrade instead of failing
    return data.age === null
      ? { status: "degraded", attempts: attempt, message: `User ${data.name} has email ${data.email}`, data, errors }
      : { status: "ok", attempts: attempt, message: `${data.name} is ${data.age} years old`, data, errors };
  }
}
