"""The agentic-rag tools against the shared tool fixtures, plus the reminder flow."""

from __future__ import annotations

from typing import Any

import pytest

from cookbook.assets import Recipe
from cookbook.knowledge import agentic_rag
from cookbook.llm import MockClient

RECIPE = Recipe("knowledge/agentic-rag")
TOOL_CASES = RECIPE.json("fixtures/tools.json")


@pytest.mark.parametrize("case", TOOL_CASES, ids=[c["id"] for c in TOOL_CASES])
def test_tool(case: dict[str, Any]) -> None:
    assert agentic_rag.tools().execute(case["tool"], case["arguments"]) == case["expect"]


def test_prose_answer_triggers_the_reminder() -> None:
    case = next(c for c in RECIPE.cases() if c["id"] == "prose-answer-gets-one-reminder")
    llm = MockClient(case["mock"])
    agentic_rag.run(llm, case["input"])
    _, _, messages = llm.calls[2]
    assert messages[-1] == {"role": "user", "content": RECIPE.prompt("reminder")}
