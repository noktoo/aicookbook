"""Runs every shared fixture case against the Python implementation with the mock client."""

from __future__ import annotations

import json
from typing import Any

import pytest

from cookbook.assets import Recipe, render
from cookbook.llm import LlmError, MockClient
from cookbook.workflows import WORKFLOWS, recipe_path


def assert_subset(expected: Any, actual: Any, path: str = "$") -> None:
    if isinstance(expected, dict):
        assert isinstance(actual, dict), f"{path}: expected object, got {actual!r}"
        for key, value in expected.items():
            assert key in actual, f"{path}.{key}: missing"
            assert_subset(value, actual[key], f"{path}.{key}")
    elif isinstance(expected, list):
        assert isinstance(actual, list) and len(actual) == len(expected), f"{path}: expected {expected!r}, got {actual!r}"
        for i, (e, a) in enumerate(zip(expected, actual, strict=True)):
            assert_subset(e, a, f"{path}[{i}]")
    else:
        assert actual == expected, f"{path}: expected {expected!r}, got {actual!r}"


CASES = [
    pytest.param(recipe_id, case, id=f"{recipe_id}/{case['id']}")
    for recipe_id in WORKFLOWS
    for case in Recipe(recipe_path(recipe_id)).cases()
]


@pytest.mark.parametrize(("recipe_id", "case"), CASES)
def test_fixture_case(recipe_id: str, case: dict[str, Any]) -> None:
    result = WORKFLOWS[recipe_id](MockClient(case["mock"]), case["input"])
    assert_subset(case["expect"], result)


def test_prompt_chaining_passes_date_and_previous_output() -> None:
    case = Recipe("workflows/01-prompt-chaining").cases()[0]
    llm = MockClient(case["mock"])
    WORKFLOWS["01-prompt-chaining"](llm, case["input"])
    (_, extract_system, _), (_, _, parse_user), _ = llm.calls
    assert case["input"]["today"] in extract_system
    assert parse_user == case["mock"]["event_extraction"]["description"]


def test_worker_sees_previous_sections() -> None:
    case = Recipe("workflows/04-orchestrator-workers").cases()[0]
    llm = MockClient(case["mock"])
    WORKFLOWS["04-orchestrator-workers"](llm, case["input"])
    worker_prompts = [user for name, _, user in llm.calls if name == "section_content"]
    assert "This is the first section." in worker_prompts[0]
    assert "=== Introduction ===" in worker_prompts[1]


def test_generator_sees_previous_feedback() -> None:
    case = Recipe("workflows/05-evaluator-optimizer").cases()[0]
    llm = MockClient(case["mock"])
    WORKFLOWS["05-evaluator-optimizer"](llm, case["input"])
    generator_prompts = [user for name, _, user in llm.calls if name == "draft"]
    assert "None yet." in generator_prompts[0]
    assert case["mock"]["evaluation"][0]["feedback"] in generator_prompts[1]


def test_memory_sends_the_full_history() -> None:
    case = Recipe("building-blocks/02-memory").cases()[0]
    llm = MockClient(case["mock"])
    WORKFLOWS["bb-02-memory"](llm, case["input"])
    ((_, _, messages),) = llm.calls
    assert messages == case["input"]["history"] + [{"role": "user", "content": case["input"]["message"]}]


def test_tools_loop_returns_tool_results_to_the_model() -> None:
    case = Recipe("building-blocks/03-tools").cases()[0]
    llm = MockClient(case["mock"])
    WORKFLOWS["bb-03-tools"](llm, case["input"])
    _, (_, _, second_call) = llm.calls
    assert [m["role"] for m in second_call] == ["user", "assistant", "tool"]
    assert second_call[2]["tool_call_id"] == "call_1"
    assert json.loads(second_call[2]["content"])["status"] == "shipped"


def test_render_fails_on_missing_variable() -> None:
    with pytest.raises(KeyError):
        render("Hello {{name}}")


def test_mock_fails_when_responses_run_out() -> None:
    with pytest.raises(LlmError):
        MockClient({}).complete_json("s", "u", "unknown", {})
