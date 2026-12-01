"""Building block 03 · Tools: the model asks, code executes, in a bounded loop. Spec: recipes/building-blocks/03-tools."""

from __future__ import annotations

import json
import logging
from collections.abc import Callable
from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

logger = logging.getLogger(__name__)
recipe = Recipe("building-blocks/03-tools")


def get_order_status(order_id: str) -> dict[str, Any]:
    """A read-only lookup in local data: deterministic, testable, no network."""
    orders = {o["order_id"]: o for o in recipe.json("data/orders.json")}
    return orders.get(order_id) or {"error": f"order not found: {order_id}"}


TOOLS: dict[str, Callable[..., dict[str, Any]]] = {"get_order_status": get_order_status}


def execute(name: str, arguments: dict[str, Any]) -> dict[str, Any]:
    # Errors are returned as tool results, so the model can react to them
    tool = TOOLS.get(name)
    return tool(**arguments) if tool else {"error": f"unknown tool: {name}"}


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    system, tools = recipe.prompt("system"), recipe.json("tools.json")
    messages: list[dict[str, Any]] = [{"role": "user", "content": input["question"]}]
    executed: list[dict[str, Any]] = []

    for step in range(1, recipe.config()["max_steps"] + 1):
        turn = llm.chat(system, messages, tools)
        if not turn["tool_calls"]:
            return {"status": "answered", "answer": turn["text"], "steps": step, "tool_calls": executed}

        messages.append({"role": "assistant", "content": turn["text"], "tool_calls": turn["tool_calls"]})
        for call in turn["tool_calls"]:
            result = execute(call["name"], call["arguments"])
            logger.info("tool %s(%s) -> %s", call["name"], call["arguments"], result)
            executed.append({"name": call["name"], "arguments": call["arguments"], "result": result})
            messages.append({"role": "tool", "tool_call_id": call["id"], "content": json.dumps(result)})

    logger.warning("max steps reached")
    return {"status": "max_steps_reached", "answer": None, "steps": recipe.config()["max_steps"], "tool_calls": executed}
