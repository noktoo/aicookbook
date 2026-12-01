"""Registry: recipe id -> run(llm, input)."""

from cookbook.agents import harness, multi_agent
from cookbook.blocks import control, feedback, intelligence, memory, recovery, streaming, tools, validation
from cookbook.context import untrusted_content, web_research
from cookbook.evals import agent_trajectory, retrieval_quality, routing_accuracy
from cookbook.knowledge import agentic_rag, hybrid_retrieval
from cookbook.mcp import agent as mcp_agent
from cookbook.workflows import evaluator_optimizer, orchestrator_workers, parallelization, prompt_chaining, routing

WORKFLOWS = {
    "01-prompt-chaining": prompt_chaining.run,
    "02-routing": routing.run,
    "03-parallelization": parallelization.run,
    "04-orchestrator-workers": orchestrator_workers.run,
    "05-evaluator-optimizer": evaluator_optimizer.run,
    "eval-routing-accuracy": routing_accuracy.run,
    "bb-01-intelligence": intelligence.run,
    "bb-02-memory": memory.run,
    "bb-03-tools": tools.run,
    "bb-04-validation": validation.run,
    "bb-05-control": control.run,
    "bb-06-recovery": recovery.run,
    "bb-07-feedback": feedback.run,
    "bb-08-streaming": streaming.run,
    "mcp-agent": mcp_agent.run,
    "kb-agentic-rag": agentic_rag.run,
    "kb-hybrid-retrieval": hybrid_retrieval.run,
    "eval-retrieval-quality": retrieval_quality.run,
    "eval-agent-trajectory": agent_trajectory.run,
    "agent-harness": harness.run,
    "agent-multi-agent": multi_agent.run,
    "ctx-web-research": web_research.run,
    "ctx-untrusted-content": untrusted_content.run,
}


def recipe_path(recipe_id: str) -> str:
    """Maps a registry id to its asset folder: eval-* -> evals/*, bb-* -> building-blocks/*, mcp-* -> mcp/*, kb-* -> knowledge/*, agent-* -> agents/*, ctx-* -> context/*, else workflows/*."""
    if recipe_id.startswith("eval-"):
        return f"evals/{recipe_id.removeprefix('eval-')}"
    if recipe_id.startswith("mcp-"):
        return f"mcp/{recipe_id.removeprefix('mcp-')}"
    if recipe_id.startswith("ctx-"):
        return f"context/{recipe_id.removeprefix('ctx-')}"
    if recipe_id.startswith("agent-"):
        return f"agents/{recipe_id.removeprefix('agent-')}"
    if recipe_id.startswith("kb-"):
        return f"knowledge/{recipe_id.removeprefix('kb-')}"
    if recipe_id.startswith("bb-"):
        return f"building-blocks/{recipe_id.removeprefix('bb-')}"
    return f"workflows/{recipe_id}"
