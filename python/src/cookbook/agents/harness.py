"""Agent harness: one agent with a runtime (knowledge base + billing API), policy hooks, budgets and a
validated structured report. Spec: recipes/agents/harness."""

from __future__ import annotations

from typing import Any

from cookbook.agents.runtime import Runtime, run_loop
from cookbook.assets import Recipe
from cookbook.llm import LlmClient

recipe = Recipe("agents/harness")


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    config = recipe.config()
    runtime = Runtime(config, recipe.root)
    tools = runtime.tools(config["file_tools"] + ["check_payment_gateway", "issue_refund"]) + recipe.json("tools.json")
    outcome = run_loop(
        llm,
        recipe.prompt("system"),
        input["task"],
        tools,
        runtime.execute,
        config["max_steps"],
        finish="submit_report",
        validate=runtime.check_refund_id,
        reminder=recipe.prompt("reminder"),
    )
    return {
        "status": outcome["status"],
        "report": outcome["final"],
        "steps": outcome["steps"],
        "refunds": runtime.billing.refunds,
        "pending_approvals": runtime.billing.pending,
        "tool_calls": outcome["tool_calls"],
    }
