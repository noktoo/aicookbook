"""Batch APIs (Anthropic Message Batches, OpenAI Batch) against a local fake: request shape, polling, result mapping."""

from __future__ import annotations

import json
import threading
from collections.abc import Iterator
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer
from typing import Any

import pytest
from anthropic import Anthropic
from openai import OpenAI

from cookbook.llm import AnthropicClient, MockClient, OpenAIClient

SCHEMA = {"type": "object", "properties": {"ok": {"type": "boolean"}}, "required": ["ok"], "additionalProperties": False}
REQUESTS = [
    {"id": "a", "system": "sys", "user": "first", "schema_name": "probe", "schema": SCHEMA},
    {"id": "b", "system": "sys", "user": "second", "schema_name": "probe", "schema": SCHEMA},
]


@contextmanager
def routes(table: dict[tuple[str, str], Any]) -> Iterator[tuple[str, list[tuple[str, str, bytes]]]]:
    """Fake HTTP API: (method, path) -> JSON value, bytes (JSONL) or a callable(base_url) returning either."""
    seen: list[tuple[str, str, bytes]] = []
    base = {"url": ""}

    class Handler(BaseHTTPRequestHandler):
        def _serve(self, method: str) -> None:
            length = int(self.headers.get("content-length", 0))
            path = self.path.split("?")[0]
            seen.append((method, path, self.rfile.read(length)))
            value = table[(method, path)]
            value = value(base["url"]) if callable(value) else value
            payload = value if isinstance(value, bytes) else json.dumps(value).encode()
            self.send_response(200)
            self.send_header("content-type", "application/octet-stream" if isinstance(value, bytes) else "application/json")
            self.send_header("content-length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def do_GET(self) -> None:
            self._serve("GET")

        def do_POST(self) -> None:
            self._serve("POST")

        def log_message(self, *args: object) -> None:
            pass

    server = HTTPServer(("127.0.0.1", 0), Handler)
    base["url"] = f"http://127.0.0.1:{server.server_port}"
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        yield base["url"], seen
    finally:
        server.shutdown()


def message(text: str, read: int = 0) -> dict[str, Any]:
    return {
        "id": "msg",
        "type": "message",
        "role": "assistant",
        "model": "claude-sonnet-5-5",
        "content": [{"type": "text", "text": text}],
        "stop_reason": "end_turn",
        "stop_sequence": None,
        "usage": {"input_tokens": 10, "output_tokens": 5, "cache_read_input_tokens": read, "cache_creation_input_tokens": 0},
    }


def anthropic_batch(status: str, base: str) -> dict[str, Any]:
    return {
        "id": "msgbatch_1",
        "type": "message_batch",
        "processing_status": status,
        "request_counts": {"processing": 0, "succeeded": 1, "errored": 1, "canceled": 0, "expired": 0},
        "created_at": "2026-12-01T00:00:00Z",
        "expires_at": "2026-12-02T00:00:00Z",
        "ended_at": None,
        "cancel_initiated_at": None,
        "archived_at": None,
        "results_url": f"{base}/v1/messages/batches/msgbatch_1/results" if status == "ended" else None,
    }


def test_anthropic_batch_polls_and_maps_results_by_custom_id(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("BATCH_POLL_SECONDS", "0")
    results = [  # out of order on purpose: results are matched by custom_id
        {
            "custom_id": "r1",
            "result": {"type": "errored", "error": {"type": "error", "error": {"type": "overloaded_error", "message": "x"}}},
        },
        {"custom_id": "r0", "result": {"type": "succeeded", "message": message('{"ok": true}', read=100)}},
    ]
    table = {
        ("POST", "/v1/messages/batches"): lambda base: anthropic_batch("in_progress", base),
        ("GET", "/v1/messages/batches/msgbatch_1"): lambda base: anthropic_batch("ended", base),
        ("GET", "/v1/messages/batches/msgbatch_1/results"): "\n".join(json.dumps(r) for r in results).encode(),
    }
    with routes(table) as (url, seen):
        out = AnthropicClient(client=Anthropic(api_key="t", base_url=url, max_retries=0)).complete_json_batch(REQUESTS)
    assert out == [{"id": "a", "value": {"ok": True}, "error": None}, {"id": "b", "value": None, "error": "errored"}]
    created = json.loads(seen[0][2])["requests"]
    assert [r["custom_id"] for r in created] == ["r0", "r1"]
    assert created[1]["params"]["messages"] == [{"role": "user", "content": "second"}]
    assert created[0]["params"]["output_config"] == {"format": {"type": "json_schema", "schema": SCHEMA}}


def test_openai_batch_uploads_jsonl_and_reads_the_output_file(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("BATCH_POLL_SECONDS", "0")

    def batch(status: str) -> dict[str, Any]:
        return {
            "id": "batch_1",
            "object": "batch",
            "endpoint": "/v1/responses",
            "input_file_id": "file_in",
            "completion_window": "24h",
            "status": status,
            "created_at": 0,
            "output_file_id": "file_out" if status == "completed" else None,
            "error_file_id": None,
        }

    def line(custom_id: str, text: str) -> str:
        body = {
            "id": "resp",
            "object": "response",
            "status": "completed",
            "output": [{"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": text}]}],
            "usage": {"input_tokens": 20, "output_tokens": 3, "input_tokens_details": {"cached_tokens": 8}},
        }
        return json.dumps({"id": "x", "custom_id": custom_id, "response": {"status_code": 200, "body": body}, "error": None})

    file = {
        "id": "file_in",
        "object": "file",
        "bytes": 1,
        "created_at": 0,
        "filename": "batch.jsonl",
        "purpose": "batch",
        "status": "processed",
    }
    table = {
        ("POST", "/v1/files"): file,
        ("POST", "/v1/batches"): batch("validating"),
        ("GET", "/v1/batches/batch_1"): batch("completed"),
        ("GET", "/v1/files/file_out/content"): (line("r1", '{"ok": false}') + "\n" + line("r0", '{"ok": true}')).encode(),
    }
    with routes(table) as (url, seen):
        out = OpenAIClient(client=OpenAI(api_key="t", base_url=f"{url}/v1", max_retries=0)).complete_json_batch(REQUESTS)
    assert out == [{"id": "a", "value": {"ok": True}, "error": None}, {"id": "b", "value": {"ok": False}, "error": None}]
    upload = seen[0][2].decode()
    assert '"custom_id": "r0"' in upload and '"url": "/v1/responses"' in upload and '"name": "probe"' in upload
    assert json.loads(seen[1][2]) == {"input_file_id": "file_in", "endpoint": "/v1/responses", "completion_window": "24h"}


def test_mock_batch_replays_request_by_request() -> None:
    llm = MockClient({"probe": [{"ok": True}, {"$error": "overloaded"}]})
    assert llm.complete_json_batch(REQUESTS) == [
        {"id": "a", "value": {"ok": True}, "error": None},
        {"id": "b", "value": None, "error": "overloaded"},
    ]
