// Registry: recipe id -> run(llm, input)
import type { Json } from "../assets.js";
import type { LlmClient } from "../llm.js";
import * as routingAccuracy from "../evals/routingAccuracy.js";
import * as evaluatorOptimizer from "./evaluatorOptimizer.js";
import * as orchestratorWorkers from "./orchestratorWorkers.js";
import * as parallelization from "./parallelization.js";
import * as promptChaining from "./promptChaining.js";
import * as routing from "./routing.js";

type Workflow = (llm: LlmClient, input: never) => Promise<unknown>;

export const WORKFLOWS: Record<string, Workflow> = {
  "01-prompt-chaining": promptChaining.run,
  "02-routing": routing.run,
  "03-parallelization": parallelization.run,
  "04-orchestrator-workers": orchestratorWorkers.run,
  "05-evaluator-optimizer": evaluatorOptimizer.run,
  "eval-routing-accuracy": routingAccuracy.run,
};

/** Maps a registry id to its asset folder: eval-* -> evals/*, everything else -> workflows/*. */
export function recipePath(id: string): string {
  return id.startsWith("eval-") ? `evals/${id.slice("eval-".length)}` : `workflows/${id}`;
}

/** Untyped entry point for CLI, server and tests (input comes from JSON). */
export function runWorkflow(id: string, llm: LlmClient, input: Json): Promise<unknown> {
  const workflow = WORKFLOWS[id];
  if (!workflow) throw new Error(`Unknown recipe: ${id}`);
  return (workflow as (llm: LlmClient, input: Json) => Promise<unknown>)(llm, input);
}
