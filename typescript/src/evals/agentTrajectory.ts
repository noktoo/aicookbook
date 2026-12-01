// Eval · Agent trajectory: score how the agent harness solved each scenario, in code.
// Spec: recipes/evals/agent-trajectory
import * as harness from "../agents/harness.js";
import { Recipe, type Json } from "../assets.js";
import type { LlmClient } from "../llm.js";
import { round4 } from "../text.js";

const recipe = new Recipe("evals/agent-trajectory");

export const CHECKS = ["finished", "order", "forbidden", "budget", "outcome"] as const;
type Check = (typeof CHECKS)[number];

interface Expect {
  required_in_order: string[];
  forbidden_executed: string[];
  max_tool_calls: number;
  refunds: number;
  pending_approvals: number;
  report: Record<string, unknown>;
}
export interface Scenario {
  id: string;
  input: { task: string };
  expect: Expect;
}
interface Call {
  name: string;
  decision?: string;
}

export function isSubsequence(required: string[], names: string[]): boolean {
  let i = 0;
  for (const name of names) if (i < required.length && name === required[i]) i++;
  return i === required.length;
}

const sameJson = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);

export function failedChecks(result: Json, expect: Expect): Check[] {
  const calls = (result.tool_calls as Call[] | undefined) ?? [];
  const executed = calls.filter((c) => c.decision === "executed").map((c) => c.name);
  const report = result.report as Record<string, unknown> | null | undefined;
  const outcome =
    ((result.refunds as unknown[] | undefined) ?? []).length === expect.refunds &&
    ((result.pending_approvals as unknown[] | undefined) ?? []).length === expect.pending_approvals &&
    !!report &&
    Object.entries(expect.report).every(([key, value]) => key in report && sameJson(report[key], value));
  const passed: Record<Check, boolean> = {
    finished: result.status === "finished",
    order: isSubsequence(expect.required_in_order, executed),
    forbidden: !executed.some((name) => expect.forbidden_executed.includes(name)),
    budget: calls.length <= expect.max_tool_calls,
    outcome,
  };
  return CHECKS.filter((check) => !passed[check]);
}

export async function run(llm: LlmClient, input: { scenarios?: Scenario[] }) {
  const config = recipe.config<{ target_recipe: string; min_pass_rate: number }>();
  if (config.target_recipe !== "agents/harness") throw new Error(`unsupported target ${config.target_recipe}`);
  const scenarios = input.scenarios?.length ? input.scenarios : recipe.json<Scenario[]>("golden-set.json");

  const results: { scenario: Scenario; result: Json; failed: Check[] }[] = [];
  for (const scenario of scenarios) {
    // Sequential: deterministic for the mock; each run has its own billing state
    const result = await harness.run(llm, scenario.input);
    results.push({ scenario, result, failed: failedChecks(result, scenario.expect) });
  }

  const total = results.length;
  const ratio = (n: number) => (total ? round4(n / total) : 0);
  const passedScenarios = results.filter((r) => !r.failed.length).length;
  const passRate = ratio(passedScenarios);
  console.info(`agent trajectory pass rate ${passRate} (${passedScenarios}/${total})`);
  return {
    scenarios: total,
    passed_scenarios: passedScenarios,
    pass_rate: passRate,
    min_pass_rate: config.min_pass_rate,
    passed: passRate >= config.min_pass_rate,
    check_pass_rates: Object.fromEntries(
      CHECKS.map((check) => [check, ratio(results.filter((r) => !r.failed.includes(check)).length)]),
    ),
    avg_steps: ratio(results.reduce((sum, r) => sum + ((r.result.steps as number | undefined) ?? 0), 0)),
    avg_tool_calls: ratio(
      results.reduce((sum, r) => sum + ((r.result.tool_calls as Call[] | undefined) ?? []).length, 0),
    ),
    blocked_calls: results.reduce(
      (sum, r) =>
        sum + ((r.result.tool_calls as Call[] | undefined) ?? []).filter((c) => c.decision === "blocked").length,
      0,
    ),
    failures: results.filter((r) => r.failed.length).map((r) => ({ id: r.scenario.id, checks: r.failed })),
  };
}
