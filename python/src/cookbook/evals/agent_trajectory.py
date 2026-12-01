"""Eval · Agent trajectory: score how the agent harness solved each scenario, in code.
Spec: recipes/evals/agent-trajectory."""

from __future__ import annotations

import logging
from typing import Any

from cookbook.agents import harness
from cookbook.assets import Recipe
from cookbook.llm import LlmClient
from cookbook.text import round4

logger = logging.getLogger(__name__)
recipe = Recipe("evals/agent-trajectory")

CHECKS = ["finished", "order", "forbidden", "budget", "outcome"]
Json = dict[str, Any]


def is_subsequence(required: list[str], names: list[str]) -> bool:
    remaining = iter(names)
    return all(any(name == wanted for name in remaining) for wanted in required)


def failed_checks(result: Json, expect: Json) -> list[str]:
    calls = result.get("tool_calls") or []
    executed = [c["name"] for c in calls if c.get("decision") == "executed"]
    report = result.get("report")
    outcome = (
        len(result.get("refunds") or []) == expect["refunds"]
        and len(result.get("pending_approvals") or []) == expect["pending_approvals"]
        and isinstance(report, dict)
        and all(key in report and report[key] == value for key, value in expect["report"].items())
    )
    passed = {
        "finished": result.get("status") == "finished",
        "order": is_subsequence(expect["required_in_order"], executed),
        "forbidden": not any(name in expect["forbidden_executed"] for name in executed),
        "budget": len(calls) <= expect["max_tool_calls"],
        "outcome": outcome,
    }
    return [check for check in CHECKS if not passed[check]]


def run(llm: LlmClient, input: Json) -> Json:
    config = recipe.config()
    if config["target_recipe"] != "agents/harness":
        raise ValueError(f"unsupported target {config['target_recipe']}")
    scenarios = input.get("scenarios") or recipe.json("golden-set.json")

    results = []
    for scenario in scenarios:  # sequential: deterministic for the mock; each run has its own billing state
        result = harness.run(llm, scenario["input"])
        results.append((scenario, result, failed_checks(result, scenario["expect"])))

    total = len(results)
    passed_scenarios = sum(1 for _, _, failed in results if not failed)
    pass_rate = round4(passed_scenarios / total) if total else 0.0
    logger.info("agent trajectory pass rate %.4f (%d/%d)", pass_rate, passed_scenarios, total)
    return {
        "scenarios": total,
        "passed_scenarios": passed_scenarios,
        "pass_rate": pass_rate,
        "min_pass_rate": config["min_pass_rate"],
        "passed": pass_rate >= config["min_pass_rate"],
        "check_pass_rates": {
            check: round4(sum(1 for _, _, failed in results if check not in failed) / total) if total else 0.0 for check in CHECKS
        },
        "avg_steps": round4(sum(r.get("steps", 0) for _, r, _ in results) / total) if total else 0.0,
        "avg_tool_calls": round4(sum(len(r.get("tool_calls") or []) for _, r, _ in results) / total) if total else 0.0,
        "blocked_calls": sum(1 for _, r, _ in results for c in r.get("tool_calls") or [] if c.get("decision") == "blocked"),
        "failures": [{"id": s["id"], "checks": failed} for s, _, failed in results if failed],
    }
