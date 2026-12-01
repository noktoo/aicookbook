"""Building block 06 · Recovery: retry transient errors, degrade or fall back. Spec: recipes/building-blocks/06-recovery."""

from __future__ import annotations

import logging
import time
from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient, LlmError

logger = logging.getLogger(__name__)
recipe = Recipe("building-blocks/06-recovery")


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    config = recipe.config()
    errors: list[str] = []

    for attempt in range(1, config["max_attempts"] + 1):
        try:
            data = llm.complete_json(recipe.prompt("system"), input["text"], "user_info", recipe.schema("user_info"))
        except LlmError as error:
            errors.append(error.code)
            if not error.retryable or attempt == config["max_attempts"]:
                logger.warning("giving up after %d attempt(s): %s", attempt, error.code)
                return {
                    "status": "fallback",
                    "attempts": attempt,
                    "message": config["fallback_message"],
                    "data": None,
                    "errors": errors,
                }
            delay = config["backoff_ms"] * 2 ** (attempt - 1) / 1000
            logger.info("retryable error %s, retrying in %.2fs", error.code, delay)
            time.sleep(delay)
            continue

        # Success, but optional data may be missing: degrade instead of failing
        if data["age"] is None:
            message, status = f"User {data['name']} has email {data['email']}", "degraded"
        else:
            message, status = f"{data['name']} is {data['age']} years old", "ok"
        return {"status": status, "attempts": attempt, "message": message, "data": data, "errors": errors}

    raise AssertionError("unreachable")
