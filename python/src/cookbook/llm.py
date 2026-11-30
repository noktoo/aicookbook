"""Minimal provider abstraction: one method that returns schema-conform JSON."""

from __future__ import annotations

import json
import logging
import os
from collections import deque
from typing import Any, Protocol

logger = logging.getLogger(__name__)

Json = dict[str, Any]

DEFAULT_MODELS = {"anthropic": "claude-sonnet-5-5", "openai": "gpt-5.4-mini"}


class LlmClient(Protocol):
    def complete_json(self, system: str, user: str, schema_name: str, schema: Json) -> Json: ...


class LlmError(RuntimeError):
    """The provider answered, but not with usable structured output."""


class AnthropicClient:
    """Claude via the Messages API with native structured outputs (output_config.format)."""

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
            raise LlmError(f"{schema_name}: stop_reason={response.stop_reason}")
        text = next((block.text for block in response.content if block.type == "text"), None)
        if text is None:
            raise LlmError(f"{schema_name}: no text block in response")
        return json.loads(text)


class OpenAIClient:
    """OpenAI via the Responses API with strict JSON schema output."""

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


class MockClient:
    """Replays canned responses by schema name. A list is replayed item by item."""

    def __init__(self, responses: dict[str, Any]) -> None:
        self._queues = {
            name: deque(value if isinstance(value, list) else [value]) for name, value in responses.items()
        }
        self.calls: list[tuple[str, str, str]] = []

    def complete_json(self, system: str, user: str, schema_name: str, schema: Json) -> Json:
        self.calls.append((schema_name, system, user))
        queue = self._queues.get(schema_name)
        if not queue:
            raise LlmError(f"mock: no (more) responses for schema '{schema_name}'")
        return json.loads(json.dumps(queue.popleft()))  # deep copy


def create_client(provider: str | None = None, model: str | None = None) -> LlmClient:
    provider = (provider or os.environ.get("LLM_PROVIDER", "anthropic")).lower()
    model = model or os.environ.get("LLM_MODEL")
    if provider == "anthropic":
        return AnthropicClient(model)
    if provider == "openai":
        return OpenAIClient(model)
    raise ValueError(f"Unknown LLM_PROVIDER '{provider}' (use anthropic or openai; mock is for tests)")
