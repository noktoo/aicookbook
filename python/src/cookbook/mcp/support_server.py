"""MCP support server: two read-only tools over local data. Spec: recipes/mcp/support-server.

Run over stdio:  uv run python -m cookbook.mcp.support_server
"""

from __future__ import annotations

import json
import re

from mcp.server import MCPServer

from cookbook.assets import Recipe

recipe = Recipe("mcp/support-server")
config = recipe.config()

server = MCPServer(name=config["name"], version=config["version"])


def _tokens(text: str) -> set[str]:
    return {t for t in re.findall(r"[a-z0-9]+", text.lower()) if len(t) >= config["min_token_length"]}


@server.tool(description="Look up the current status of an order by its ID (format like A-1001).")
def get_order_status(order_id: str) -> str:
    orders = {o["order_id"]: o for o in recipe.json("data/orders.json")}
    # Results are one text block with JSON, so every client parses them the same way
    return json.dumps(orders.get(order_id) or {"error": f"order not found: {order_id}"})


@server.tool(description="Search the shop FAQ (returns, shipping, payment, refunds, warranty).")
def search_faq(query: str) -> str:
    query_tokens = _tokens(query)
    scored = [
        (len(query_tokens & _tokens(f"{entry['question']} {entry['answer']}")), index, entry)
        for index, entry in enumerate(recipe.json("data/faq.json"))
    ]
    ranked = sorted((s for s in scored if s[0] > 0), key=lambda s: (-s[0], s[1]))
    return json.dumps({"results": [entry for _, _, entry in ranked[: config["max_faq_results"]]]})


if __name__ == "__main__":
    server.run(transport="stdio")  # logs go to stderr; stdout carries the protocol
