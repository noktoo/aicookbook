"""Building block 07 · Feedback: human approval, asynchronous. Spec: recipes/building-blocks/07-feedback."""

from __future__ import annotations

from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

recipe = Recipe("building-blocks/07-feedback")


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    system, request = recipe.prompt("system"), input["request"]
    decisions = list(input.get("decisions") or [])
    draft = llm.chat(system, [{"role": "user", "content": request}])["text"]
    revisions, reviews = 0, list[dict[str, Any]]()

    while True:
        if len(reviews) == len(decisions):
            # No decision yet: hand back and resume later, never block waiting for a human
            return {"status": "pending_approval", "draft": draft, "revisions": revisions, "reviews": reviews}
        decision = decisions[len(reviews)]
        reviews.append({"approved": decision["approved"], "comment": decision.get("comment", "")})
        if decision["approved"]:
            return {"status": "approved", "draft": draft, "revisions": revisions, "reviews": reviews}
        if revisions == recipe.config()["max_revisions"]:
            return {"status": "rejected", "draft": draft, "revisions": revisions, "reviews": reviews}

        draft = llm.chat(
            system,
            [
                {"role": "user", "content": request},
                {"role": "assistant", "content": draft},
                {"role": "user", "content": recipe.prompt("revise.user", comment=decision.get("comment", ""))},
            ],
        )["text"]
        revisions += 1
