"""Building block 05 · Control: the LLM classifies, code decides. Spec: recipes/building-blocks/05-control."""

from __future__ import annotations

from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

recipe = Recipe("building-blocks/05-control")


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    text = input["input"]
    intent = llm.complete_json(
        recipe.prompt("classify.system"), text, "intent_classification", recipe.schema("intent_classification")
    )

    # Plain code decides what happens next; only questions need another LLM call
    if intent["intent"] == "question":
        turn = llm.chat(recipe.prompt("answer.system"), [{"role": "user", "content": text}])
        response, handled_by = turn["text"], "llm"
    elif intent["intent"] == "request":
        response, handled_by = f"Processing your request: {text}", "code"
    else:
        response, handled_by = f"I understand your concern about: {text}. Let me escalate this.", "code"

    return {"intent": intent["intent"], "confidence": intent["confidence"], "handled_by": handled_by, "response": response}
