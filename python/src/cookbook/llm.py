"""Minimal provider abstraction.

Two operations cover every recipe:

- complete_json(system, user, schema_name, schema) -> dict
    one call with native structured output
- chat(system, messages, tools=None) -> Turn
    multi-turn conversation with optional tool use, in a provider-neutral message format:
      {"role": "user" | "assistant", "content": str}
      {"role": "assistant", "content": str | None, "tool_calls": [{"id", "name", "arguments": dict}]}
      {"role": "tool", "tool_call_id": str, "content": str}
    A Turn is {"text": str | None, "tool_calls": [{"id", "name", "arguments": dict}]}.
    Tool definitions are {"name", "description", "input_schema"}.
"""

from __future__ import annotations

import json
import logging
import os
from collections import deque
from typing import Any, Protocol

logger = logging.getLogger(__name__)

Json = dict[str, Any]
Message = dict[str, Any]
Turn = dict[str, Any]

DEFAULT_MODELS = {"anthropic": "claude-sonnet-5-5", "openai": "gpt-5.4-mini"}
RETRYABLE_CODES = {"overloaded", "rate_limited", "timeout"}


class LlmClient(Protocol):
    def complete_json(self, system: str, user: str, schema_name: str, schema: Json) -> Json: ...

    def chat(self, system: str, messages: list[Message], tools: list[Json] | None = None) -> Turn: ...


class LlmError(RuntimeError):
    """The provider failed or did not return a usable answer. `retryable` marks transient errors."""

    def __init__(self, message: str, code: str = "llm_error", retryable: bool = False) -> None:
        super().__init__(message)
        self.code = code
        self.retryable = retryable


class AnthropicClient:
    """Claude via the Messages API: native structured outputs (output_config.format) and tool use."""

    def __init__(self, model: str | None = None, max_tokens: int = 8192, client: Any = None) -> None:
        from anthropic import Anthropic  # imported lazily: only needed for this provider

        self._client = client or Anthropic()  # reads ANTHROPIC_API_KEY
        self._model = model or DEFAULT_MODELS["anthropic"]
        self._max_tokens = max_tokens

    def complete_json(self, system: str, user: str, schema_name: str, schema: Json) -> Json:
        logger.info("anthropic %s -> %s", self._model, schema_name)
        response = self._client.messages.create(
            model=self._model,
            max_tokens=self._max_tokens,
            system=system,
            messages=[{"role": "user", "content": user}],
            output_config={"format": {"type": "json_schema", "schema": schema}},
        )
        if response.stop_reason in ("max_tokens", "refusal"):
            raise LlmError(f"{schema_name}: stop_reason={response.stop_reason}", code=response.stop_reason)
        text = next((block.text for block in response.content if block.type == "text"), None)
        if text is None:
            raise LlmError(f"{schema_name}: no text block in response")
        return json.loads(text)

    def chat(self, system: str, messages: list[Message], tools: list[Json] | None = None) -> Turn:
        logger.info("anthropic %s -> chat (%d messages)", self._model, len(messages))
        kwargs: dict[str, Any] = {}
        if tools:
            kwargs["tools"] = [
                {"name": t["name"], "description": t["description"], "input_schema": t["input_schema"]} for t in tools
            ]
        response = self._client.messages.create(
            model=self._model,
            max_tokens=self._max_tokens,
            system=system,
            messages=_to_anthropic(messages),
            **kwargs,
        )
        if response.stop_reason in ("max_tokens", "refusal"):
            raise LlmError(f"chat: stop_reason={response.stop_reason}", code=response.stop_reason)
        texts = [block.text for block in response.content if block.type == "text"]
        calls = [
            {"id": block.id, "name": block.name, "arguments": dict(block.input)}
            for block in response.content
            if block.type == "tool_use"
        ]
        return {"text": "".join(texts) if texts else None, "tool_calls": calls}


def _to_anthropic(messages: list[Message]) -> list[Json]:
    """Neutral messages -> Anthropic: tool calls become tool_use blocks, consecutive tool results share one user turn."""
    out: list[Json] = []
    for message in messages:
        if message["role"] == "tool":
            block = {"type": "tool_result", "tool_use_id": message["tool_call_id"], "content": message["content"]}
            if out and out[-1]["role"] == "user" and isinstance(out[-1]["content"], list):
                out[-1]["content"].append(block)
            else:
                out.append({"role": "user", "content": [block]})
        elif message.get("tool_calls"):
            blocks: list[Json] = [{"type": "text", "text": message["content"]}] if message.get("content") else []
            blocks += [
                {"type": "tool_use", "id": c["id"], "name": c["name"], "input": c["arguments"]}
                for c in message["tool_calls"]
            ]
            out.append({"role": "assistant", "content": blocks})
        else:
            out.append({"role": message["role"], "content": message["content"]})
    return out


class OpenAIClient:
    """OpenAI via the Responses API: strict JSON schema output and function calling."""

    def __init__(self, model: str | None = None, client: Any = None) -> None:
        from openai import OpenAI

        self._client = client or OpenAI()  # reads OPENAI_API_KEY
        self._model = model or DEFAULT_MODELS["openai"]

    def complete_json(self, system: str, user: str, schema_name: str, schema: Json) -> Json:
        logger.info("openai %s -> %s", self._model, schema_name)
        response = self._client.responses.create(
            model=self._model,
            instructions=system,
            input=user,
            text={"format": {"type": "json_schema", "name": schema_name, "schema": schema, "strict": True}},
        )
        if not response.output_text:
            raise LlmError(f"{schema_name}: empty output (status={response.status})")
        return json.loads(response.output_text)

    def chat(self, system: str, messages: list[Message], tools: list[Json] | None = None) -> Turn:
        logger.info("openai %s -> chat (%d messages)", self._model, len(messages))
        kwargs: dict[str, Any] = {}
        if tools:
            kwargs["tools"] = [
                {
                    "type": "function",
                    "name": t["name"],
                    "description": t["description"],
                    "parameters": t["input_schema"],
                    "strict": True,
                }
                for t in tools
            ]
        response = self._client.responses.create(
            model=self._model, instructions=system, input=_to_openai(messages), **kwargs
        )
        calls = [
            {"id": item.call_id, "name": item.name, "arguments": json.loads(item.arguments)}
            for item in response.output
            if item.type == "function_call"
        ]
        return {"text": response.output_text or None, "tool_calls": calls}


def _to_openai(messages: list[Message]) -> list[Json]:
    """Neutral messages -> Responses API input items (function_call / function_call_output)."""
    out: list[Json] = []
    for message in messages:
        if message["role"] == "tool":
            out.append({"type": "function_call_output", "call_id": message["tool_call_id"], "output": message["content"]})
        elif message.get("tool_calls"):
            if message.get("content"):
                out.append({"role": "assistant", "content": message["content"]})
            out += [
                {"type": "function_call", "call_id": c["id"], "name": c["name"], "arguments": json.dumps(c["arguments"])}
                for c in message["tool_calls"]
            ]
        else:
            out.append({"role": message["role"], "content": message["content"]})
    return out


class MockClient:
    """Replays canned responses: by schema name for complete_json, under "chat" for chat.

    A list is replayed item by item. An item {"$error": code} raises LlmError(code);
    overloaded, rate_limited and timeout are retryable.
    """

    def __init__(self, responses: dict[str, Any]) -> None:
        self._queues = {
            name: deque(value if isinstance(value, list) else [value]) for name, value in responses.items()
        }
        self.calls: list[tuple[str, str, Any]] = []

    def _next(self, key: str) -> Any:
        queue = self._queues.get(key)
        if not queue:
            raise LlmError(f"mock: no (more) responses for '{key}'")
        item = json.loads(json.dumps(queue.popleft()))  # deep copy
        if isinstance(item, dict) and "$error" in item:
            code = item["$error"]
            raise LlmError(f"mock error: {code}", code=code, retryable=code in RETRYABLE_CODES)
        return item

    def complete_json(self, system: str, user: str, schema_name: str, schema: Json) -> Json:
        self.calls.append((schema_name, system, user))
        return self._next(schema_name)

    def chat(self, system: str, messages: list[Message], tools: list[Json] | None = None) -> Turn:
        self.calls.append(("chat", system, json.loads(json.dumps(messages))))
        return self._next("chat")


def create_client(provider: str | None = None, model: str | None = None) -> LlmClient:
    provider = (provider or os.environ.get("LLM_PROVIDER", "anthropic")).lower()
    model = model or os.environ.get("LLM_MODEL")
    if provider == "anthropic":
        return AnthropicClient(model)
    if provider == "openai":
        return OpenAIClient(model)
    raise ValueError(f"Unknown LLM_PROVIDER '{provider}' (use anthropic or openai; mock is for tests)")
