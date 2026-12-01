"""Multi-agent orchestration: an orchestrator delegates to specialist subagents, each with its own prompt,
tools and context; only their final answers come back. Spec: recipes/agents/multi-agent."""

from __future__ import annotations

import logging
from typing import Any

from cookbook.agents.runtime import Runtime, run_loop
from cookbook.assets import Recipe
from cookbook.llm import LlmClient

logger = logging.getLogger(__name__)
recipe = Recipe("agents/multi-agent")


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    config = recipe.config()
    runtime = Runtime(config, recipe.root)
    own_tools = {d["name"]: d for d in recipe.json("tools.json")}
    tools = [own_tools.get(n) or runtime.definitions[n] for n in config["orchestrator_tools"]]
    delegations: list[dict[str, Any]] = []

    def execute(name: str, args: dict[str, Any]) -> tuple[dict[str, Any], str]:
        if name != "delegate":
            return runtime.execute(name, args)
        agent = config["agents"].get(args.get("agent", ""))
        if agent is None:
            return {"error": f"unknown agent: {args.get('agent')}"}, "blocked"
        # Context isolation: the subagent sees only its task, never the orchestrator's conversation
        outcome = run_loop(
            llm,
            recipe.prompt(args["agent"]),
            args["task"],
            runtime.tools(agent["tools"]),
            runtime.execute,
            config["subagent_max_steps"],
        )
        delegations.append(
            {
                "agent": args["agent"],
                "task": args["task"],
                "status": outcome["status"],
                "answer": outcome["final"],
                "steps": outcome["steps"],
                "tool_calls": outcome["tool_calls"],
            }
        )
        logger.info("delegate %s -> %s", args["agent"], outcome["status"])
        return {"agent": args["agent"], "status": outcome["status"], "answer": outcome["final"]}, "executed"

    outcome = run_loop(
        llm,
        recipe.prompt("orchestrator"),
        input["task"],
        tools,
        execute,
        config["max_steps"],
        finish="submit_report",
        validate=runtime.check_refund_id,
        reminder=recipe.prompt("reminder"),
    )
    return {
        "status": outcome["status"],
        "report": outcome["final"],
        "steps": outcome["steps"],
        "delegations": delegations,
        "refunds": runtime.billing.refunds,
        "pending_approvals": runtime.billing.pending,
        "tool_calls": outcome["tool_calls"],
    }
