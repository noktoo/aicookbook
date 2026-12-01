"""01 · Prompt chaining: extract -> gate -> parse -> confirm. Spec: recipes/workflows/01-prompt-chaining."""

from __future__ import annotations

import json
import logging
from typing import Any

from cookbook.assets import Recipe, today_text
from cookbook.llm import LlmClient

logger = logging.getLogger(__name__)
recipe = Recipe("workflows/01-prompt-chaining")


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    config = recipe.config()
    today = input.get("today") or today_text()
    user_input = input["user_input"]

    # Step 1: is this a calendar event at all?
    extraction = llm.complete_json(
        recipe.prompt("extract.system", today=today),
        user_input,
        "event_extraction",
        recipe.schema("event_extraction"),
    )

    # Gate: plain code decides whether the chain continues
    if not extraction["is_calendar_event"] or extraction["confidence_score"] < config["confidence_threshold"]:
        logger.warning("gate failed: %s", extraction)
        return {"status": "rejected", "extraction": extraction, "details": None, "confirmation": None}

    # Step 2: structured event details
    details = llm.complete_json(
        recipe.prompt("parse.system", today=today),
        extraction["description"],
        "event_details",
        recipe.schema("event_details"),
    )

    # Step 3: user-facing confirmation, based on step 2's output
    confirmation = llm.complete_json(
        recipe.prompt("confirm.system", assistant_name=config["assistant_name"]),
        json.dumps(details),
        "event_confirmation",
        recipe.schema("event_confirmation"),
    )
    return {"status": "accepted", "extraction": extraction, "details": details, "confirmation": confirmation}
