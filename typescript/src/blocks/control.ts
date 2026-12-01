// Building block 05 · Control: the LLM classifies, code decides. Spec: recipes/building-blocks/05-control
import { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";
import { ask } from "../workflows/structured.js";

const recipe = new Recipe("building-blocks/05-control");

interface IntentClassification {
  intent: "question" | "request" | "complaint";
  confidence: number;
  reasoning: string;
}
export interface ControlResult {
  intent: string;
  confidence: number;
  handled_by: "llm" | "code";
  response: string | null;
}

export async function run(llm: LlmClient, input: { input: string }): Promise<ControlResult> {
  const text = input.input;
  const { intent, confidence } = await ask<IntentClassification>(
    llm,
    recipe,
    recipe.prompt("classify.system"),
    text,
    "intent_classification",
  );

  // Plain code decides what happens next; only questions need another LLM call
  switch (intent) {
    case "question": {
      const turn = await llm.chat(recipe.prompt("answer.system"), [{ role: "user", content: text }]);
      return { intent, confidence, handled_by: "llm", response: turn.text };
    }
    case "request":
      return { intent, confidence, handled_by: "code", response: `Processing your request: ${text}` };
    default:
      return {
        intent,
        confidence,
        handled_by: "code",
        response: `I understand your concern about: ${text}. Let me escalate this.`,
      };
  }
}
