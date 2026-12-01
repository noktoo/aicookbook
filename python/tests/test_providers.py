"""Checks the exact HTTP requests the provider adapters send, without network or API keys."""

from __future__ import annotations

import json
import socket
import threading
from collections.abc import Iterator
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest
from anthropic import Anthropic
from openai import OpenAI

from cookbook.llm import AnthropicClient, LlmError, OllamaClient, OpenAIClient

SCHEMA = {
    "type": "object",
    "properties": {"ok": {"type": "boolean", "description": "ok"}},
    "required": ["ok"],
    "additionalProperties": False,
}


@contextmanager
def fake_api(response_body: dict | bytes, content_type: str = "application/json") -> Iterator[tuple[str, list[tuple[str, dict]]]]:
    """Local HTTP server that records requests and answers with a canned body (JSON, SSE or NDJSON)."""
    seen: list[tuple[str, dict]] = []

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            length = int(self.headers.get("content-length", 0))
            seen.append((self.path, json.loads(self.rfile.read(length))))
            payload = response_body if isinstance(response_body, bytes) else json.dumps(response_body).encode()
            self.send_response(200)
            self.send_header("content-type", content_type)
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
    with fake_api(
        {
            "id": "msg_1",
            "type": "message",
            "role": "assistant",
            "model": "claude-sonnet-5-5",
            "content": [{"type": "text", "text": '{"ok": true}'}],
            "stop_reason": "end_turn",
            "stop_sequence": None,
            "usage": {"input_tokens": 1, "output_tokens": 1},
        }
    ) as (url, seen):
        llm = AnthropicClient(client=Anthropic(api_key="test", base_url=url, max_retries=0))
        assert llm.complete_json("sys", "hello", "probe", SCHEMA) == {"ok": True}
    path, body = seen[0]
    assert path == "/v1/messages"
    assert body["system"] == "sys"
    assert body["messages"] == [{"role": "user", "content": "hello"}]
    assert body["output_config"] == {"format": {"type": "json_schema", "schema": SCHEMA}}


def test_openai_uses_responses_api_with_strict_schema() -> None:
    with fake_api(
        {
            "id": "resp_1",
            "object": "response",
            "created_at": 0,
            "model": "gpt-5.4-mini",
            "status": "completed",
            "output": [
                {
                    "type": "message",
                    "id": "m1",
                    "role": "assistant",
                    "status": "completed",
                    "content": [{"type": "output_text", "text": '{"ok": true}', "annotations": []}],
                }
            ],
            "parallel_tool_calls": True,
            "tool_choice": "auto",
            "tools": [],
        }
    ) as (url, seen):
        llm = OpenAIClient(client=OpenAI(api_key="test", base_url=f"{url}/v1", max_retries=0))
        assert llm.complete_json("sys", "hello", "probe", SCHEMA) == {"ok": True}
    path, body = seen[0]
    assert path == "/v1/responses"
    assert body["instructions"] == "sys"
    assert body["input"] == "hello"
    assert body["text"] == {"format": {"type": "json_schema", "name": "probe", "schema": SCHEMA, "strict": True}}


TOOLS = [
    {
        "name": "get_order_status",
        "description": "Look up an order",
        "input_schema": {
            "type": "object",
            "properties": {"order_id": {"type": "string"}},
            "required": ["order_id"],
            "additionalProperties": False,
        },
    }
]

CONVERSATION = [
    {"role": "user", "content": "Where is A-1001?"},
    {
        "role": "assistant",
        "content": None,
        "tool_calls": [{"id": "call_1", "name": "get_order_status", "arguments": {"order_id": "A-1001"}}],
    },
    {"role": "tool", "tool_call_id": "call_1", "content": '{"status": "shipped"}'},
]


def test_anthropic_chat_maps_tools_and_tool_results() -> None:
    with fake_api(
        {
            "id": "msg_2",
            "type": "message",
            "role": "assistant",
            "model": "claude-sonnet-5-5",
            "content": [
                {"type": "text", "text": "Checking."},
                {"type": "tool_use", "id": "toolu_9", "name": "get_order_status", "input": {"order_id": "A-1002"}},
            ],
            "stop_reason": "tool_use",
            "stop_sequence": None,
            "usage": {"input_tokens": 1, "output_tokens": 1},
        }
    ) as (url, seen):
        llm = AnthropicClient(client=Anthropic(api_key="test", base_url=url, max_retries=0))
        turn = llm.chat("sys", CONVERSATION, TOOLS)

    assert turn == {
        "text": "Checking.",
        "tool_calls": [{"id": "toolu_9", "name": "get_order_status", "arguments": {"order_id": "A-1002"}}],
    }
    _, body = seen[0]
    assert body["tools"] == TOOLS
    assert body["messages"] == [
        {"role": "user", "content": "Where is A-1001?"},
        {
            "role": "assistant",
            "content": [{"type": "tool_use", "id": "call_1", "name": "get_order_status", "input": {"order_id": "A-1001"}}],
        },
        {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "call_1", "content": '{"status": "shipped"}'}]},
    ]


def test_openai_chat_maps_function_calls_and_outputs() -> None:
    with fake_api(
        {
            "id": "resp_2",
            "object": "response",
            "created_at": 0,
            "model": "gpt-5.4-mini",
            "status": "completed",
            "output": [
                {
                    "type": "function_call",
                    "id": "fc_1",
                    "call_id": "call_9",
                    "name": "get_order_status",
                    "arguments": '{"order_id": "A-1002"}',
                    "status": "completed",
                }
            ],
            "parallel_tool_calls": True,
            "tool_choice": "auto",
            "tools": [],
        }
    ) as (url, seen):
        llm = OpenAIClient(client=OpenAI(api_key="test", base_url=f"{url}/v1", max_retries=0))
        turn = llm.chat("sys", CONVERSATION, TOOLS)

    assert turn == {
        "text": None,
        "tool_calls": [{"id": "call_9", "name": "get_order_status", "arguments": {"order_id": "A-1002"}}],
    }
    _, body = seen[0]
    assert body["instructions"] == "sys"
    assert body["tools"] == [
        {
            "type": "function",
            "name": "get_order_status",
            "description": "Look up an order",
            "parameters": TOOLS[0]["input_schema"],
            "strict": True,
        }
    ]
    assert body["input"] == [
        {"role": "user", "content": "Where is A-1001?"},
        {"type": "function_call", "call_id": "call_1", "name": "get_order_status", "arguments": '{"order_id": "A-1001"}'},
        {"type": "function_call_output", "call_id": "call_1", "output": '{"status": "shipped"}'},
    ]


def test_ollama_uses_native_chat_with_format_schema() -> None:
    with fake_api(
        {"model": "qwen3:8b", "message": {"role": "assistant", "content": '{"ok": true}'}, "done": True, "done_reason": "stop"}
    ) as (url, seen):
        llm = OllamaClient(host=url)
        assert llm.complete_json("sys", "hello", "probe", SCHEMA) == {"ok": True}
    path, body = seen[0]
    assert path == "/api/chat"
    assert body == {
        "model": "qwen3:8b",
        "stream": False,
        "format": SCHEMA,
        "messages": [{"role": "system", "content": "sys"}, {"role": "user", "content": "hello"}],
    }


def test_ollama_chat_maps_tools_and_tool_results() -> None:
    with fake_api(
        {
            "model": "qwen3:8b",
            "done": True,
            "done_reason": "stop",
            "message": {
                "role": "assistant",
                "content": "",
                "tool_calls": [{"function": {"name": "get_order_status", "arguments": {"order_id": "A-1002"}}}],
            },
        }
    ) as (url, seen):
        llm = OllamaClient(host=url.removeprefix("http://"))  # OLLAMA_HOST may come without a scheme
        turn = llm.chat("sys", CONVERSATION, TOOLS)

    assert turn == {
        "text": None,
        "tool_calls": [{"id": "ollama_call_1", "name": "get_order_status", "arguments": {"order_id": "A-1002"}}],
    }
    _, body = seen[0]
    assert body["tools"] == [
        {
            "type": "function",
            "function": {"name": "get_order_status", "description": "Look up an order", "parameters": TOOLS[0]["input_schema"]},
        }
    ]
    assert body["messages"] == [
        {"role": "system", "content": "sys"},
        {"role": "user", "content": "Where is A-1001?"},
        {
            "role": "assistant",
            "content": "",
            "tool_calls": [{"function": {"name": "get_order_status", "arguments": {"order_id": "A-1001"}}}],
        },
        {"role": "tool", "content": '{"status": "shipped"}', "tool_name": "get_order_status"},
    ]


def test_ollama_unreachable_is_a_clear_error() -> None:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    with pytest.raises(LlmError) as error:
        OllamaClient(host=f"http://127.0.0.1:{port}").complete_json("sys", "hi", "probe", SCHEMA)
    assert error.value.code == "unreachable"


def test_openai_embeddings_keep_input_order() -> None:
    with fake_api(
        {
            "object": "list",
            "model": "text-embedding-3-small",
            "usage": {"prompt_tokens": 2, "total_tokens": 2},
            "data": [
                {"object": "embedding", "index": 1, "embedding": [0.0, 1.0]},
                {"object": "embedding", "index": 0, "embedding": [1.0, 0.0]},
            ],
        }
    ) as (url, seen):
        llm = OpenAIClient(client=OpenAI(api_key="test", base_url=f"{url}/v1", max_retries=0))
        assert llm.embed(["a", "b"]) == [[1.0, 0.0], [0.0, 1.0]]
    path, body = seen[0]
    assert path == "/v1/embeddings"
    assert body["model"] == "text-embedding-3-small" and body["input"] == ["a", "b"]


def test_ollama_embeddings_use_api_embed() -> None:
    with fake_api({"model": "embeddinggemma", "embeddings": [[0.6, 0.8], [1, 0]]}) as (url, seen):
        assert OllamaClient(host=url).embed(["a", "b"]) == [[0.6, 0.8], [1.0, 0.0]]
    path, body = seen[0]
    assert path == "/api/embed"
    assert body == {"model": "embeddinggemma", "input": ["a", "b"]}


def sse(*events: tuple[str, dict]) -> bytes:
    return "".join(f"event: {name}\ndata: {json.dumps(data)}\n\n" for name, data in events).encode()


def test_anthropic_stream_text_yields_text_deltas() -> None:
    message = {
        "id": "msg_1",
        "type": "message",
        "role": "assistant",
        "model": "claude-sonnet-5-5",
        "content": [],
        "stop_reason": None,
        "stop_sequence": None,
        "usage": {"input_tokens": 5, "output_tokens": 1},
    }
    body = sse(
        ("message_start", {"type": "message_start", "message": message}),
        ("content_block_start", {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}}),
        ("content_block_delta", {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "Hel"}}),
        ("content_block_delta", {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "lo"}}),
        ("content_block_stop", {"type": "content_block_stop", "index": 0}),
        (
            "message_delta",
            {"type": "message_delta", "delta": {"stop_reason": "end_turn", "stop_sequence": None}, "usage": {"output_tokens": 2}},
        ),
        ("message_stop", {"type": "message_stop"}),
    )
    with fake_api(body, "text/event-stream") as (url, seen):
        llm = AnthropicClient(client=Anthropic(api_key="test", base_url=url, max_retries=0))
        assert list(llm.stream_text("sys", [{"role": "user", "content": "hi"}])) == ["Hel", "lo"]
    _, request = seen[0]
    assert request["stream"] is True and request["system"] == "sys"


def test_openai_stream_text_yields_output_text_deltas() -> None:
    response = {
        "id": "resp_1",
        "object": "response",
        "created_at": 0,
        "model": "gpt-5.4-mini",
        "output": [],
        "status": "completed",
        "parallel_tool_calls": True,
        "tool_choice": "auto",
        "tools": [],
        "usage": {
            "input_tokens": 3,
            "output_tokens": 2,
            "total_tokens": 5,
            "input_tokens_details": {"cached_tokens": 0},
            "output_tokens_details": {"reasoning_tokens": 0},
        },
    }
    delta = {"type": "response.output_text.delta", "item_id": "m1", "output_index": 0, "content_index": 0, "logprobs": []}
    body = sse(
        ("response.output_text.delta", {**delta, "delta": "Hel", "sequence_number": 1}),
        ("response.output_text.delta", {**delta, "delta": "lo", "sequence_number": 2}),
        ("response.completed", {"type": "response.completed", "response": response, "sequence_number": 3}),
    )
    with fake_api(body, "text/event-stream") as (url, seen):
        llm = OpenAIClient(client=OpenAI(api_key="test", base_url=f"{url}/v1", max_retries=0))
        assert list(llm.stream_text("sys", [{"role": "user", "content": "hi"}])) == ["Hel", "lo"]
    _, request = seen[0]
    assert request["stream"] is True and request["instructions"] == "sys"


def test_ollama_stream_text_reads_ndjson() -> None:
    lines = [
        {"model": "qwen3:8b", "message": {"role": "assistant", "content": "Hel"}, "done": False},
        {"model": "qwen3:8b", "message": {"role": "assistant", "content": "lo"}, "done": False},
        {
            "model": "qwen3:8b",
            "message": {"role": "assistant", "content": ""},
            "done": True,
            "prompt_eval_count": 4,
            "eval_count": 2,
        },
    ]
    body = "".join(json.dumps(line) + "\n" for line in lines).encode()
    with fake_api(body, "application/x-ndjson") as (url, seen):
        assert list(OllamaClient(host=url).stream_text("sys", [{"role": "user", "content": "hi"}])) == ["Hel", "lo"]
    path, request = seen[0]
    assert path == "/api/chat"
    assert request == {
        "model": "qwen3:8b",
        "stream": True,
        "messages": [{"role": "system", "content": "sys"}, {"role": "user", "content": "hi"}],
    }
