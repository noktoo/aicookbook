"""Usage capture per provider call, cost estimation and the listener hook."""

from __future__ import annotations

import contextlib

from anthropic import Anthropic
from test_providers import SCHEMA, fake_api

from cookbook.llm import AnthropicClient, OllamaClient
from cookbook.telemetry import LlmCall, UsageMeter, add_listener, cost_usd, load_pricing, remove_listener


def test_anthropic_call_reports_usage() -> None:
    meter = UsageMeter()
    add_listener(meter)
    try:
        with fake_api(
            {
                "id": "msg_1",
                "type": "message",
                "role": "assistant",
                "model": "claude-sonnet-5-5",
                "content": [{"type": "text", "text": '{"ok": true}'}],
                "stop_reason": "end_turn",
                "stop_sequence": None,
                "usage": {"input_tokens": 1200, "output_tokens": 300},
            }
        ) as (url, _):
            AnthropicClient(client=Anthropic(api_key="test", base_url=url, max_retries=0)).complete_json(
                "s", "u", "probe", SCHEMA
            )
    finally:
        remove_listener(meter)
    (call,) = meter.calls
    assert (call.provider, call.model, call.operation, call.schema_name) == ("anthropic", "claude-sonnet-5-5", "chat", "probe")
    assert (call.input_tokens, call.output_tokens, call.error) == (1200, 300, None)
    summary = meter.summary()
    assert summary["by_model"]["anthropic/claude-sonnet-5-5"]["cost_usd"] == (1200 * 2.0 + 300 * 10.0) / 1_000_000
    assert summary["calls"] == 1 and summary["prices_as_of"]


def test_failed_call_is_recorded_with_error() -> None:
    meter = UsageMeter()
    add_listener(meter)
    try:
        with contextlib.suppress(Exception):
            OllamaClient(host="http://127.0.0.1:9").complete_json("s", "u", "probe", SCHEMA)
    finally:
        remove_listener(meter)
    assert meter.calls[0].error == "unreachable"


def test_cost_uses_wildcards_and_unknown_models() -> None:
    pricing = load_pricing()
    assert cost_usd(LlmCall("ollama", "qwen3:8b", "chat", None, 5000, 500), pricing) == 0.0
    assert cost_usd(LlmCall("openai", "some-future-model", "chat", None, 10, 10), pricing) is None
    assert cost_usd(LlmCall("openai", "gpt-5.4-mini", "chat", None, None, None), pricing) is None
