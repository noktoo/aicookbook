"""Building block 02 · Memory: the application passes the conversation. Spec: recipes/building-blocks/02-memory."""

from __future__ import annotations

from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

recipe = Recipe("building-blocks/02-memory")


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    # The model is stateless: everything it should "remember" is sent again with this call
    history = list(input.get("history") or [])
    messages = history + [{"role": "user", "content": input["message"]}]
    turn = llm.chat(recipe.prompt("system"), messages)
    # Return the updated history; the caller stores it (session, database, cache)
    return {"answer": turn["text"], "history": messages + [{"role": "assistant", "content": turn["text"]}]}
