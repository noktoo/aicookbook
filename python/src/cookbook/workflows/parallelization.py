"""03 · Parallelization: independent guardrails run concurrently. Spec: recipes/workflows/03-parallelization."""

from __future__ import annotations

import logging
from concurrent.futures import ThreadPoolExecutor
from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

logger = logging.getLogger(__name__)
recipe = Recipe("workflows/03-parallelization")


def _check(llm: LlmClient, name: str, user_input: str) -> dict[str, Any]:
    return llm.complete_json(recipe.prompt(f"{name}.system"), user_input, name, recipe.schema(name))


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    user_input = input["user_input"]

    # Both checks are independent: total latency ~ the slower one, not the sum
    with ThreadPoolExecutor(max_workers=2) as pool:
        calendar_future = pool.submit(_check, llm, "calendar_validation", user_input)
        security_future = pool.submit(_check, llm, "security_check", user_input)
        calendar, security = calendar_future.result(), security_future.result()

    valid = (
        calendar["is_calendar_request"]
        and calendar["confidence_score"] >= recipe.config()["confidence_threshold"]
        and security["is_safe"]
    )
    if not valid:
        logger.warning("validation failed: calendar=%s security=%s", calendar, security)
    return {"valid": valid, "calendar": calendar, "security": security}
