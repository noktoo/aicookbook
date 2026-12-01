"""The support server, tested through a real MCP client connection (in-process and over stdio)."""

from __future__ import annotations

import json
import sys
from typing import Any

import pytest
from mcp import Client, StdioServerParameters

from cookbook.assets import Recipe
from cookbook.mcp import agent
from cookbook.mcp.support_server import server

CASES = Recipe("mcp/support-server").cases()
pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


async def _check(client: Client, case: dict[str, Any]) -> None:
    if "list_tools" in case:
        tools = (await client.list_tools()).tools
        assert sorted(t.name for t in tools) == case["list_tools"]
        for tool in tools:
            assert tool.input_schema["required"], f"{tool.name} must declare its required parameters"
    else:
        result = await client.call_tool(case["call"]["tool"], case["call"]["arguments"])
        assert json.loads(result.content[0].text) == case["expect"]


@pytest.mark.parametrize("case", CASES, ids=[c["id"] for c in CASES])
async def test_support_server_in_process(case: dict[str, Any]) -> None:
    async with Client(server) as client:
        await _check(client, case)


async def test_support_server_over_stdio() -> None:
    params = StdioServerParameters(command=sys.executable, args=["-m", "cookbook.mcp.support_server"])
    async with Client(params) as client:
        for case in CASES:
            await _check(client, case)


@pytest.mark.parametrize("anyio_backend", ["asyncio"])
def test_strict_schema_normalises_sdk_output(anyio_backend: str) -> None:
    schema = {"type": "object", "title": "x", "properties": {"order_id": {"type": "string", "title": "Order Id"}}}
    assert agent.strict_schema(schema) == {
        "type": "object",
        "properties": {"order_id": {"type": "string"}},
        "required": ["order_id"],
        "additionalProperties": False,
    }
