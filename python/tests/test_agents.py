"""Agent runtime details the fixtures do not show directly: context isolation and the message flow."""

from __future__ import annotations

from cookbook.assets import Recipe
from cookbook.llm import MockClient
from cookbook.workflows import WORKFLOWS


def test_subagent_sees_only_its_task() -> None:
    case = next(c for c in Recipe("agents/multi-agent").cases() if c["id"] == "research-refund-draft-review")
    llm = MockClient(case["mock"])
    WORKFLOWS["agent-multi-agent"](llm, case["input"])
    chats = [c for c in llm.calls if c[0] == "chat"]
    researcher_system, researcher_messages = chats[1][1], chats[1][2]
    assert researcher_system == Recipe("agents/multi-agent").prompt("researcher")
    assert researcher_messages == [{"role": "user", "content": case["mock"]["chat"][0]["tool_calls"][0]["arguments"]["task"]}]
    # The orchestrator gets the researcher's answer back as a tool result, not its tool calls
    orchestrator_second = chats[4][2]
    assert orchestrator_second[-1]["role"] == "tool"
    assert "check_payment_gateway" not in orchestrator_second[-1]["content"]


def test_tool_budget_is_shared_and_enforced() -> None:
    case = next(c for c in Recipe("agents/harness").cases() if c["id"] == "invented-refund-id-is-rejected")
    chat = [
        {"text": None, "tool_calls": [{"id": f"c{i}", "name": "list_files", "arguments": {"pattern": None}} for i in range(25)]}
    ]
    result = WORKFLOWS["agent-harness"](MockClient({"chat": chat + case["mock"]["chat"][-1:]}), case["input"])
    decisions = [c["decision"] for c in result["tool_calls"]]
    assert decisions[:20] == ["executed"] * 20 and decisions[20:25] == ["blocked"] * 5
    assert result["tool_calls"][20]["result"] == {"error": "tool call budget of 20 exhausted; finish now"}
    assert result["status"] == "finished"
