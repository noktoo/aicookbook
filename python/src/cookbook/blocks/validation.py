"""Building block 04 · Validation: structured output plus semantic checks in code. Spec: recipes/building-blocks/04-validation."""

from __future__ import annotations

from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

recipe = Recipe("building-blocks/04-validation")


def validate(result: dict[str, Any], config: dict[str, Any]) -> list[str]:
    """What the schema cannot express: non-empty text and value ranges."""
    errors = []
    if not result["task"].strip():
        errors.append("task must not be empty")
    if not config["min_priority"] <= result["priority"] <= config["max_priority"]:
        errors.append(
            f"priority must be between {config['min_priority']} and {config['max_priority']} (got {result['priority']})"
        )
    return errors


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    config = recipe.config()
    system, schema = recipe.prompt("system"), recipe.schema("task_result")
    user = input["input"]

    for attempt in range(1, config["max_attempts"] + 1):
        result = llm.complete_json(system, user, "task_result", schema)
        errors = validate(result, config)
        if not errors:
            return {"status": "valid", "attempts": attempt, "result": result, "errors": []}
        # Repair: same input, plus what was wrong
        user = recipe.prompt("retry.user", input=input["input"], errors="; ".join(errors))

    return {"status": "invalid", "attempts": config["max_attempts"], "result": result, "errors": errors}
