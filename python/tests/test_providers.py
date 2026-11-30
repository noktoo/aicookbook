"""Checks the exact HTTP requests the provider adapters send, without network or API keys."""

from __future__ import annotations

import json
import threading
from collections.abc import Iterator
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer

from anthropic import Anthropic
from openai import OpenAI

from cookbook.llm import AnthropicClient, OpenAIClient

SCHEMA = {
    "type": "object",
    "properties": {"ok": {"type": "boolean", "description": "ok"}},
    "required": ["ok"],
    "additionalProperties": False,
}


@contextmanager
def fake_api(response_body: dict) -> Iterator[tuple[str, list[tuple[str, dict]]]]:
    """Local HTTP server that records requests and answers with a canned JSON body."""
    seen: list[tuple[str, dict]] = []

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:  # noqa: N802
            length = int(self.headers.get("content-length", 0))
            seen.append((self.path, json.loads(self.rfile.read(length))))
            payload = json.dumps(response_body).encode()
            self.send_response(200)
            self.send_header("content-type", "application/json")
            self.send_header("content-length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *args: object) -> None:
            pass

    server = HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        yield f"http://127.0.0.1:{server.server_port}", seen
    finally:
        server.shutdown()


def test_anthropic_uses_native_structured_output() -> None:
    with fake_api({
        "id": "msg_1", "type": "message", "role": "assistant", "model": "claude-sonnet-5-5",
        "content": [{"type": "text", "text": '{"ok": true}'}],
        "stop_reason": "end_turn", "stop_sequence": None,
        "usage": {"input_tokens": 1, "output_tokens": 1},
    }) as (url, seen):
        llm = AnthropicClient(client=Anthropic(api_key="test", base_url=url, max_retries=0))
        assert llm.complete_json("sys", "hello", "probe", SCHEMA) == {"ok": True}
    path, body = seen[0]
    assert path == "/v1/messages"
    assert body["system"] == "sys"
    assert body["messages"] == [{"role": "user", "content": "hello"}]
    assert body["output_config"] == {"format": {"type": "json_schema", "schema": SCHEMA}}


def test_openai_uses_responses_api_with_strict_schema() -> None:
    with fake_api({
        "id": "resp_1", "object": "response", "created_at": 0, "model": "gpt-5.4-mini", "status": "completed",
        "output": [{"type": "message", "id": "m1", "role": "assistant", "status": "completed",
                    "content": [{"type": "output_text", "text": '{"ok": true}', "annotations": []}]}],
        "parallel_tool_calls": True, "tool_choice": "auto", "tools": [],
    }) as (url, seen):
        llm = OpenAIClient(client=OpenAI(api_key="test", base_url=f"{url}/v1", max_retries=0))
        assert llm.complete_json("sys", "hello", "probe", SCHEMA) == {"ok": True}
    path, body = seen[0]
    assert path == "/v1/responses"
    assert body["instructions"] == "sys"
    assert body["input"] == "hello"
    assert body["text"] == {"format": {"type": "json_schema", "name": "probe", "schema": SCHEMA, "strict": True}}
