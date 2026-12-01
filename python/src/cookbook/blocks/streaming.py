"""Building block 08 · Streaming: the answer as text deltas. Spec: recipes/building-blocks/08-streaming."""

from __future__ import annotations

from collections.abc import Callable, Iterator
from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

recipe = Recipe("building-blocks/08-streaming")


def stream(llm: LlmClient, input: dict[str, Any]) -> Iterator[str]:
    """The deltas, for callers that forward them (SSE, a terminal)."""
    return llm.stream_text(recipe.prompt("system"), [{"role": "user", "content": input["prompt"]}])


def run(llm: LlmClient, input: dict[str, Any], on_delta: Callable[[str], None] | None = None) -> dict[str, Any]:
    parts: list[str] = []
    for delta in stream(llm, input):
        parts.append(delta)
        if on_delta:
            on_delta(delta)
    return {"answer": "".join(parts), "chunks": len(parts)}
