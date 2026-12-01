"""MCP agent: discover tools from an MCP server and bridge them into the chat tool loop. Spec: recipes/mcp/agent."""

from __future__ import annotations

import asyncio
import json
import logging
import os
import shlex
from typing import Any

from mcp import Client, StdioServerParameters

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

logger = logging.getLogger(__name__)
recipe = Recipe("mcp/agent")


def strict_schema(schema: dict[str, Any]) -> dict[str, Any]:
    """SDK-generated schemas differ; normalise to what both providers' strict modes accept."""
    properties = {
        name: {k: v for k, v in definition.items() if k != "title"}
        for name, definition in (schema.get("properties") or {}).items()
    }
    return {"type": "object", "properties": properties, "required": list(properties), "additionalProperties": False}


def _server() -> Any:
    """MCP_SERVER_COMMAND (any language, over stdio) or the in-process Python support server."""
    command = os.environ.get("MCP_SERVER_COMMAND")
    if command:
        program, *args = shlex.split(command)
        return StdioServerParameters(command=program, args=args)
    from cookbook.mcp.support_server import server

    return server


def _parse(result: Any) -> dict[str, Any]:
    text = next((block.text for block in result.content if getattr(block, "type", "") == "text"), "")
    if result.is_error:
        return {"error": text}
    try:
        parsed = json.loads(text)
        return parsed if isinstance(parsed, dict) else {"result": parsed}
    except json.JSONDecodeError:
        return {"text": text}


async def _run(llm: LlmClient, input: dict[str, Any], server: Any) -> dict[str, Any]:
    # The session is closed when the block exits, also on errors (lifecycle)
    async with Client(server) as client:
        listed = (await client.list_tools()).tools
        tools = [
            {"name": t.name, "description": t.description or "", "input_schema": strict_schema(t.input_schema)} for t in listed
        ]
        known = {t.name for t in listed}
        system, max_steps = recipe.prompt("system"), recipe.config()["max_steps"]
        messages: list[dict[str, Any]] = [{"role": "user", "content": input["question"]}]
        executed: list[dict[str, Any]] = []
        base = {"tools": sorted(known), "tool_calls": executed}

        for step in range(1, max_steps + 1):
            turn = llm.chat(system, messages, tools)
            if not turn["tool_calls"]:
                return {"status": "answered", "answer": turn["text"], "steps": step, **base}
            messages.append({"role": "assistant", "content": turn["text"], "tool_calls": turn["tool_calls"]})
            for call in turn["tool_calls"]:
                if call["name"] in known:
                    result = _parse(await client.call_tool(call["name"], call["arguments"]))
                else:
                    result = {"error": f"unknown tool: {call['name']}"}
                logger.info("mcp %s(%s) -> %s", call["name"], call["arguments"], result)
                executed.append({"name": call["name"], "arguments": call["arguments"], "result": result})
                messages.append({"role": "tool", "tool_call_id": call["id"], "content": json.dumps(result)})

        return {"status": "max_steps_reached", "answer": None, "steps": max_steps, **base}


def run(llm: LlmClient, input: dict[str, Any], server: Any = None) -> dict[str, Any]:
    return asyncio.run(_run(llm, input, server if server is not None else _server()))
