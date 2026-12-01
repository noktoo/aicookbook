"""02 · Routing: classify, then hand over to a specialised handler. Spec: recipes/workflows/02-routing."""

from __future__ import annotations

import logging
from typing import Any
from urllib.parse import quote

from cookbook.assets import Recipe, today_text
from cookbook.llm import LlmClient

logger = logging.getLogger(__name__)
recipe = Recipe("workflows/02-routing")


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    today = input.get("today") or today_text()

    route = llm.complete_json(
        recipe.prompt("route.system"),
        input["user_input"],
        "calendar_request_type",
        recipe.schema("calendar_request_type"),
    )
    result: dict[str, Any] = {"status": None, "route": route, "details": None, "response": None}

    if route["confidence_score"] < recipe.config()["confidence_threshold"]:
        logger.warning("low confidence: %s", route["confidence_score"])
        return {**result, "status": "low_confidence"}

    if route["request_type"] == "new_event":
        details = llm.complete_json(
            recipe.prompt("new_event.system", today=today),
            route["description"],
            "new_event_details",
            recipe.schema("new_event_details"),
        )
        response = {
            "success": True,
            "message": f"Created new event '{details['name']}' for {details['date']} with {', '.join(details['participants'])}",
            "calendar_link": f"calendar://new?event={quote(details['name'], safe='')}",
        }
    elif route["request_type"] == "modify_event":
        details = llm.complete_json(
            recipe.prompt("modify_event.system", today=today),
            route["description"],
            "modify_event_details",
            recipe.schema("modify_event_details"),
        )
        response = {
            "success": True,
            "message": f"Modified event '{details['event_identifier']}' with the requested changes",
            "calendar_link": f"calendar://modify?event={quote(details['event_identifier'], safe='')}",
        }
    else:
        logger.warning("unsupported request type: %s", route["request_type"])
        return {**result, "status": "unsupported"}

    return {**result, "status": "handled", "details": details, "response": response}
