// Registry: recipe id -> run(llm, input)
import type { Json } from "../assets.js";
import type { LlmClient } from "../llm.js";
import * as agentTrajectory from "../evals/agentTrajectory.js";
import * as retrievalQuality from "../evals/retrievalQuality.js";
import * as agentHarness from "../agents/harness.js";
import * as multiAgent from "../agents/multiAgent.js";
import * as untrustedContent from "../context/untrustedContent.js";
import * as webResearch from "../context/webResearch.js";
import * as routingAccuracy from "../evals/routingAccuracy.js";
import * as bbControl from "../blocks/control.js";
import * as bbFeedback from "../blocks/feedback.js";
import * as bbIntelligence from "../blocks/intelligence.js";
import * as bbStreaming from "../blocks/streaming.js";
import * as bbMemory from "../blocks/memory.js";
import * as bbRecovery from "../blocks/recovery.js";
import * as bbTools from "../blocks/tools.js";
import * as bbValidation from "../blocks/validation.js";
import * as agenticRag from "../knowledge/agenticRag.js";
import * as hybridRetrieval from "../knowledge/hybridRetrieval.js";
import * as mcpAgent from "../mcp/agent.js";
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
  "bb-01-intelligence": bbIntelligence.run,
  "bb-02-memory": bbMemory.run,
  "bb-03-tools": bbTools.run,
  "bb-04-validation": bbValidation.run,
  "bb-05-control": bbControl.run,
  "bb-06-recovery": bbRecovery.run,
  "bb-07-feedback": bbFeedback.run,
  "bb-08-streaming": (llm, input: { prompt: string }) => bbStreaming.run(llm, input),
  "mcp-agent": mcpAgent.run,
  "kb-agentic-rag": agenticRag.run,
  "kb-hybrid-retrieval": hybridRetrieval.run,
  "eval-retrieval-quality": retrievalQuality.run,
  "eval-agent-trajectory": agentTrajectory.run,
  "agent-harness": agentHarness.run,
  "agent-multi-agent": multiAgent.run,
  "ctx-web-research": webResearch.run,
  "ctx-untrusted-content": untrustedContent.run,
};

/** Recipes that can also stream their answer as text deltas (server: POST /api/recipes/{id}/stream). */
export const STREAMS: Record<string, (llm: LlmClient, input: never) => AsyncIterable<string>> = {
  "bb-08-streaming": bbStreaming.stream,
};

/** Maps a registry id to its asset folder: eval-* -> evals/*, bb-* -> building-blocks/*, mcp-* -> mcp/*, kb-* -> knowledge/*, agent-* -> agents/*, ctx-* -> context/*, else workflows/*. */
export function recipePath(id: string): string {
  if (id.startsWith("eval-")) return `evals/${id.slice("eval-".length)}`;
  if (id.startsWith("bb-")) return `building-blocks/${id.slice("bb-".length)}`;
  if (id.startsWith("ctx-")) return `context/${id.slice("ctx-".length)}`;
  if (id.startsWith("agent-")) return `agents/${id.slice("agent-".length)}`;
  if (id.startsWith("kb-")) return `knowledge/${id.slice("kb-".length)}`;
  if (id.startsWith("mcp-")) return `mcp/${id.slice("mcp-".length)}`;
  return `workflows/${id}`;
}

/** Untyped entry point for CLI, server and tests (input comes from JSON). */
export function runWorkflow(id: string, llm: LlmClient, input: Json): Promise<unknown> {
  const workflow = WORKFLOWS[id];
  if (!workflow) throw new Error(`Unknown recipe: ${id}`);
  return (workflow as (llm: LlmClient, input: Json) => Promise<unknown>)(llm, input);
}
