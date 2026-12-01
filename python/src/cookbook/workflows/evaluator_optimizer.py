"""05 · Evaluator-optimizer: generate, check, give feedback, repeat. Spec: recipes/workflows/05-evaluator-optimizer."""

from __future__ import annotations

import logging
from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

logger = logging.getLogger(__name__)
recipe = Recipe("workflows/05-evaluator-optimizer")


def _rule_check(content: str, max_words: int | None) -> dict[str, Any] | None:
    """Deterministic checks in code. Returns an evaluation if a rule fails, otherwise None."""
    words = len(content.split())
    if max_words is not None and words > max_words:
        return {
            "status": "NEEDS_IMPROVEMENT",
            "feedback": f"The text has {words} words; the limit is {max_words}. Shorten it.",
            "issues": [f"At most {max_words} words"],
        }
    return None


def _format_attempts(history: list[dict[str, Any]]) -> str:
    if not history:
        return "None yet."
    return "\n\n".join(
        f"Attempt {i}:\n{h['draft']['content']}\nFeedback: {h['evaluation']['feedback']}" for i, h in enumerate(history, start=1)
    )


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    task, max_words = input["task"], input.get("max_words")
    criteria = "\n".join(f"- {c}" for c in input["criteria"])
    history: list[dict[str, Any]] = []

    for iteration in range(1, recipe.config()["max_iterations"] + 1):
        # Generate, with all earlier attempts and their feedback
        draft = llm.complete_json(
            recipe.prompt("generator.system"),
            recipe.prompt("generator.user", task=task, criteria=criteria, previous_attempts=_format_attempts(history)),
            "draft",
            recipe.schema("draft"),
        )

        # Cheap rule checks first; the LLM evaluator only judges what code cannot
        evaluation = _rule_check(draft["content"], max_words)
        evaluated_by = "rule"
        if evaluation is None:
            evaluation = llm.complete_json(
                recipe.prompt("evaluator.system"),
                recipe.prompt("evaluator.user", task=task, criteria=criteria, draft=draft["content"]),
                "evaluation",
                recipe.schema("evaluation"),
            )
            evaluated_by = "llm"

        history.append({"draft": draft, "evaluated_by": evaluated_by, "evaluation": evaluation})
        logger.info("iteration %d: %s (%s)", iteration, evaluation["status"], evaluated_by)
        if evaluation["status"] == "PASS":
            return {"status": "accepted", "iterations": iteration, "final": draft["content"], "history": history}

    logger.warning("max iterations reached without PASS")
    return {
        "status": "max_iterations_reached",
        "iterations": len(history),
        "final": history[-1]["draft"]["content"],
        "history": history,
    }
