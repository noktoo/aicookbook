// Agent harness: one agent with a runtime (knowledge base + billing API), policy hooks, budgets and a
// validated structured report. Spec: recipes/agents/harness
import { Recipe, type Json } from "../assets.js";
import type { LlmClient, ToolDefinition } from "../llm.js";
import { Runtime, runLoop, type RuntimeConfig } from "./runtime.js";

const recipe = new Recipe("agents/harness");

interface HarnessConfig extends RuntimeConfig {
  file_tools: string[];
  max_steps: number;
}

export async function run(llm: LlmClient, input: { task: string }): Promise<Json> {
  const config = recipe.config<HarnessConfig>();
  const runtime = new Runtime(config, recipe.root);
  const tools = [
    ...runtime.tools([...config.file_tools, "check_payment_gateway", "issue_refund"]),
    ...recipe.json<ToolDefinition[]>("tools.json"),
  ];
  const outcome = await runLoop(
    llm,
    recipe.prompt("system"),
    input.task,
    tools,
    runtime.execute,
    config.max_steps,
    "submit_report",
    runtime.checkRefundId,
    recipe.prompt("reminder"),
  );
  return {
    status: outcome.status,
    report: outcome.final,
    steps: outcome.steps,
    refunds: runtime.billing.refunds,
    pending_approvals: runtime.billing.pending,
    tool_calls: outcome.tool_calls,
  };
}
