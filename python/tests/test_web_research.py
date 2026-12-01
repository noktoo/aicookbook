"""The web research tools against the shared tool fixtures (offline snapshot backend)."""

from __future__ import annotations

from typing import Any

import pytest

from cookbook.assets import Recipe
from cookbook.context.web_research import OfflineWeb, Research, html_to_text

CASES = Recipe("context/web-research").json("fixtures/tools.json")


@pytest.mark.parametrize("case", CASES, ids=[c["id"] for c in CASES])
def test_tool(case: dict[str, Any]) -> None:
    if case["tool"] == "html_to_text":
        assert html_to_text(case["arguments"]["html"]) == case["expect"]
    else:
        assert Research(OfflineWeb()).execute(case["tool"], case["arguments"])[0] == case["expect"]
