"""04 · Orchestrator-workers: plan at runtime, write sections, review. Spec: recipes/workflows/04-orchestrator-workers."""

from __future__ import annotations

import logging
from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

logger = logging.getLogger(__name__)
recipe = Recipe("workflows/04-orchestrator-workers")


def _format_sections(sections: list[dict[str, Any]]) -> str:
    return "\n\n".join(f"=== {s['section_type']} ===\n{s['content']['content']}" for s in sections)


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    config = recipe.config()
    topic = input["topic"]
    target_length = input.get("target_length") or config["default_target_length"]
    style = input.get("style") or config["default_style"]
    system = recipe.prompt("system")

    # Orchestrator: decide which subtasks exist
    plan = llm.complete_json(
        system,
        recipe.prompt("orchestrator.user", topic=topic, target_length=target_length, style=style),
        "orchestrator_plan",
        recipe.schema("orchestrator_plan"),
    )
    logger.info("planned %d sections", len(plan["sections"]))

    # Workers: one call per planned section, each sees the sections written so far
    sections: list[dict[str, Any]] = []
    for task in plan["sections"]:
        logger.info("writing section: %s", task["section_type"])
        content = llm.complete_json(
            system,
            recipe.prompt(
                "worker.user",
                topic=topic,
                section_type=task["section_type"],
                description=task["description"],
                style_guide=task["style_guide"],
                target_length=task["target_length"],
                previous_sections=_format_sections(sections) or "This is the first section.",
            ),
            "section_content",
            recipe.schema("section_content"),
        )
        sections.append({"section_type": task["section_type"], "content": content})

    # Reviewer: synthesise and polish
    review = llm.complete_json(
        system,
        recipe.prompt("reviewer.user", topic=topic, audience=plan["target_audience"], sections=_format_sections(sections)),
        "review_feedback",
        recipe.schema("review_feedback"),
    )
    return {"plan": plan, "sections": sections, "review": review}
