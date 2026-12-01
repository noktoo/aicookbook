// 05 · Evaluator-optimizer: generate, check, give feedback, repeat. Spec: recipes/workflows/05-evaluator-optimizer
import { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";
import { ask } from "./structured.js";

const recipe = new Recipe("workflows/05-evaluator-optimizer");

export interface EvaluatorOptimizerInput {
  task: string;
  criteria: string[];
  max_words?: number | null;
}
export interface Draft {
  content: string;
  notes: string;
}
export interface Evaluation {
  status: "PASS" | "NEEDS_IMPROVEMENT";
  feedback: string;
  issues: string[];
}
export interface Attempt {
  draft: Draft;
  evaluated_by: "rule" | "llm";
  evaluation: Evaluation;
}
export interface EvaluatorOptimizerResult {
  status: "accepted" | "max_iterations_reached";
  iterations: number;
  final: string;
  history: Attempt[];
}

/** Deterministic checks in code. Returns an evaluation if a rule fails, otherwise null. */
function ruleCheck(content: string, maxWords: number | null | undefined): Evaluation | null {
  const words = content.trim().split(/\s+/).filter(Boolean).length;
  if (maxWords != null && words > maxWords) {
    return {
      status: "NEEDS_IMPROVEMENT",
      feedback: `The text has ${words} words; the limit is ${maxWords}. Shorten it.`,
      issues: [`At most ${maxWords} words`],
    };
  }
  return null;
}

const formatAttempts = (history: Attempt[]) =>
  history.length === 0
    ? "None yet."
    : history.map((h, i) => `Attempt ${i + 1}:\n${h.draft.content}\nFeedback: ${h.evaluation.feedback}`).join("\n\n");

export async function run(llm: LlmClient, input: EvaluatorOptimizerInput): Promise<EvaluatorOptimizerResult> {
  const { task } = input;
  const criteria = input.criteria.map((c) => `- ${c}`).join("\n");
  const history: Attempt[] = [];
  const maxIterations = recipe.config<{ max_iterations: number }>().max_iterations;

  for (let iteration = 1; iteration <= maxIterations; iteration++) {
    // Generate, with all earlier attempts and their feedback
    const draft = await ask<Draft>(
      llm,
      recipe,
      recipe.prompt("generator.system"),
      recipe.prompt("generator.user", { task, criteria, previous_attempts: formatAttempts(history) }),
      "draft",
    );

    // Cheap rule checks first; the LLM evaluator only judges what code cannot
    let evaluation = ruleCheck(draft.content, input.max_words);
    let evaluatedBy: Attempt["evaluated_by"] = "rule";
    if (!evaluation) {
      evaluation = await ask<Evaluation>(
        llm,
        recipe,
        recipe.prompt("evaluator.system"),
        recipe.prompt("evaluator.user", { task, criteria, draft: draft.content }),
        "evaluation",
      );
      evaluatedBy = "llm";
    }

    history.push({ draft, evaluated_by: evaluatedBy, evaluation });
    console.info(`iteration ${iteration}: ${evaluation.status} (${evaluatedBy})`);
    if (evaluation.status === "PASS")
      return { status: "accepted", iterations: iteration, final: draft.content, history };
  }

  console.warn("max iterations reached without PASS");
  return {
    status: "max_iterations_reached",
    iterations: history.length,
    final: history.at(-1)!.draft.content,
    history,
  };
}
