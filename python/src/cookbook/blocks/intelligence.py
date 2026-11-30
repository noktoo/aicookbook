"""Building block 01 · Intelligence: one plain LLM call. Spec: recipes/building-blocks/01-intelligence."""

from __future__ import annotations

from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

recipe = Recipe("building-blocks/01-intelligence")


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    turn = llm.chat(recipe.prompt("system"), [{"role": "user", "content": input["prompt"]}])
    return {"answer": turn["text"]}
