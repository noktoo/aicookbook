// Eval · Routing accuracy: score the 02-routing router against a golden set. Spec: recipes/evals/routing-accuracy
import { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";

const recipe = new Recipe("evals/routing-accuracy");

interface Config {
  target_recipe: string;
  target_prompt: string;
  target_schema: string;
  labels: string[];
  min_accuracy: number;
}
export interface EvalCase {
  id: string;
  input: { user_input: string };
  expected: string;
}
export interface EvalInput {
  cases?: EvalCase[];
  /** Use the provider batch API (completeJsonBatch). */
  batch?: boolean;
}
export interface LabelScore {
  precision: number | null;
  recall: number | null;
  support: number;
}
export interface EvalResult {
  total: number;
  correct: number;
  accuracy: number;
  min_accuracy: number;
  passed: boolean;
  per_label: Record<string, LabelScore>;
  failures: { id: string; expected: string; predicted: string; confidence: number }[];
}

const ratio = (numerator: number, denominator: number) => (denominator ? numerator / denominator : null);

export async function run(llm: LlmClient, input: EvalInput): Promise<EvalResult> {
  const config = recipe.config<Config>();
  const target = new Recipe(config.target_recipe);
  const system = target.prompt(config.target_prompt);
  const schema = target.schema(config.target_schema);
  const cases = input.cases?.length ? input.cases : recipe.json<EvalCase[]>("golden-set.json");

  const results: { case: EvalCase; predicted: string; confidence: number }[] = [];
  if (input.batch) {
    // Batch API: about half the price, results within 24 h; for large golden sets and nightly runs
    const items = await llm.completeJsonBatch(
      cases.map((c) => ({ id: c.id, system, user: c.input.user_input, schema_name: config.target_schema, schema })),
    );
    items.forEach((item, i) => {
      const route = item.value ?? { request_type: `error:${item.error}`, confidence_score: 0 };
      results.push({
        case: cases[i]!,
        predicted: route.request_type as string,
        confidence: route.confidence_score as number,
      });
    });
  } else {
    // Sequential on purpose: deterministic order for the mock, gentle on rate limits
    for (const c of cases) {
      const route = await llm.completeJson(system, c.input.user_input, config.target_schema, schema);
      results.push({ case: c, predicted: route.request_type as string, confidence: route.confidence_score as number });
    }
  }

  const correct = results.filter((r) => r.predicted === r.case.expected).length;
  const per_label: Record<string, LabelScore> = {};
  for (const label of config.labels) {
    const tp = results.filter((r) => r.predicted === label && r.case.expected === label).length;
    const predicted = results.filter((r) => r.predicted === label).length;
    const support = results.filter((r) => r.case.expected === label).length;
    per_label[label] = { precision: ratio(tp, predicted), recall: ratio(tp, support), support };
  }

  const accuracy = results.length ? correct / results.length : 0;
  console.info(`routing accuracy ${accuracy.toFixed(3)} (${correct}/${results.length})`);
  return {
    total: results.length,
    correct,
    accuracy,
    min_accuracy: config.min_accuracy,
    passed: accuracy >= config.min_accuracy,
    per_label,
    failures: results
      .filter((r) => r.predicted !== r.case.expected)
      .map((r) => ({ id: r.case.id, expected: r.case.expected, predicted: r.predicted, confidence: r.confidence })),
  };
}
