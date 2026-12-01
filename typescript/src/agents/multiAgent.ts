// Multi-agent orchestration: an orchestrator delegates to specialist subagents, each with its own prompt,
// tools and context; only their final answers come back. Spec: recipes/agents/multi-agent
import { Recipe, type Json } from "../assets.js";
import type { LlmClient, ToolDefinition } from "../llm.js";
import { Runtime, runLoop, type Decision, type LoggedCall, type RuntimeConfig } from "./runtime.js";

const recipe = new Recipe("agents/multi-agent");

interface MultiAgentConfig extends RuntimeConfig {
  max_steps: number;
  subagent_max_steps: number;
  orchestrator_tools: string[];
  agents: Record<string, { description: string; tools: string[] }>;
}

interface Delegation {
  agent: string;
  task: string;
  status: string;
  answer: Json | string | null;
  steps: number;
  tool_calls: LoggedCall[];
}

export async function run(llm: LlmClient, input: { task: string }): Promise<Json> {
  const config = recipe.config<MultiAgentConfig>();
  const runtime = new Runtime(config, recipe.root);
  const own = new Map(recipe.json<ToolDefinition[]>("tools.json").map((d) => [d.name, d]));
  const tools = config.orchestrator_tools.map((n) => own.get(n) ?? runtime.definitions.get(n)!);
  const delegations: Delegation[] = [];

  const execute = async (name: string, args: Json): Promise<[Json, Decision]> => {
    if (name !== "delegate") return runtime.execute(name, args);
    const agentName = String(args.agent ?? "");
    const agent = Object.hasOwn(config.agents, agentName) ? config.agents[agentName] : undefined;
    if (!agent) return [{ error: `unknown agent: ${agentName}` }, "blocked"];
    const task = String(args.task ?? "");
    // Context isolation: the subagent sees only its task, never the orchestrator's conversation
    const outcome = await runLoop(
      llm,
      recipe.prompt(agentName),
      task,
      runtime.tools(agent.tools),
      runtime.execute,
      config.subagent_max_steps,
    );
    delegations.push({
      agent: agentName,
      task,
      status: outcome.status,
      answer: outcome.final,
      steps: outcome.steps,
      tool_calls: outcome.tool_calls,
    });
    console.info(`delegate ${agentName} -> ${outcome.status}`);
    return [{ agent: agentName, status: outcome.status, answer: outcome.final }, "executed"];
  };

  const outcome = await runLoop(
    llm,
    recipe.prompt("orchestrator"),
    input.task,
    tools,
    execute,
    config.max_steps,
    "submit_report",
    runtime.checkRefundId,
    recipe.prompt("reminder"),
  );
  return {
    status: outcome.status,
    report: outcome.final,
    steps: outcome.steps,
    delegations,
    refunds: runtime.billing.refunds,
    pending_approvals: runtime.billing.pending,
    tool_calls: outcome.tool_calls,
  };
}
