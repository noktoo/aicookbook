// 01 · Prompt chaining: extract -> gate -> parse -> confirm. Spec: recipes/workflows/01-prompt-chaining
import { Recipe, todayText } from "../assets.js";
import type { LlmClient } from "../llm.js";
import { ask } from "./structured.js";
import type { EventConfirmation, EventDetails, EventExtraction, PromptChainingResult } from "./types.js";

const recipe = new Recipe("workflows/01-prompt-chaining");

export interface PromptChainingInput {
  user_input: string;
  today?: string;
}

export async function run(llm: LlmClient, input: PromptChainingInput): Promise<PromptChainingResult> {
  const config = recipe.config<{ confidence_threshold: number; assistant_name: string }>();
  const today = input.today ?? todayText();

  // Step 1: is this a calendar event at all?
  const extraction = await ask<EventExtraction>(
    llm,
    recipe,
    recipe.prompt("extract.system", { today }),
    input.user_input,
    "event_extraction",
  );

  // Gate: plain code decides whether the chain continues
  if (!extraction.is_calendar_event || extraction.confidence_score < config.confidence_threshold) {
    console.warn("gate failed", extraction);
    return { status: "rejected", extraction, details: null, confirmation: null };
  }

  // Step 2: structured event details
  const details = await ask<EventDetails>(
    llm,
    recipe,
    recipe.prompt("parse.system", { today }),
    extraction.description,
    "event_details",
  );

  // Step 3: user-facing confirmation, based on step 2's output
  const confirmation = await ask<EventConfirmation>(
    llm,
    recipe,
    recipe.prompt("confirm.system", { assistant_name: config.assistant_name }),
    JSON.stringify(details),
    "event_confirmation",
  );

  return { status: "accepted", extraction, details, confirmation };
}
