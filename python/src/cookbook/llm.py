"""Minimal provider abstraction.

Two operations cover every recipe:

- complete_json(system, user, schema_name, schema) -> dict
    one call with native structured output
- embed(texts) -> list of vectors
    embeddings for retrieval (OpenAI, Ollama, or the deterministic hash embedder; Anthropic has none)
- stream_text(system, messages) -> iterator of text deltas (no tools), for UIs that show the answer as it arrives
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
import time
import urllib.error
import urllib.request
from collections import deque
from collections.abc import Callable, Iterator
from typing import Any, Protocol

from cookbook.telemetry import observe
from cookbook.text import fnv1a32, tokenize

logger = logging.getLogger(__name__)

Json = dict[str, Any]
Message = dict[str, Any]
Turn = dict[str, Any]

DEFAULT_MODELS = {"anthropic": "claude-sonnet-5-5", "openai": "gpt-5.4-mini", "ollama": "qwen3:8b"}
DEFAULT_OLLAMA_HOST = "http://localhost:11434"
DEFAULT_EMBEDDING_MODELS = {"openai": "text-embedding-3-small", "ollama": "embeddinggemma"}
HASH_EMBEDDING_DIM = 256
RETRYABLE_CODES = {"overloaded", "rate_limited", "timeout"}


class LlmClient(Protocol):
    def complete_json(self, system: str, user: str, schema_name: str, schema: Json) -> Json: ...

    def chat(self, system: str, messages: list[Message], tools: list[Json] | None = None) -> Turn: ...

    def embed(self, texts: list[str]) -> list[list[float]]: ...

    def stream_text(self, system: str, messages: list[Message]) -> Iterator[str]: ...

    def complete_json_batch(self, requests: list[Json]) -> list[Json]: ...


class Embedder(Protocol):
    def embed(self, texts: list[str]) -> list[list[float]]: ...


def sequential_batch(llm: LlmClient, requests: list[Json]) -> list[Json]:
    """complete_json_batch for providers without a batch API (Ollama, mock): one call after the other."""
    out = []
    for r in requests:
        try:
            out.append(
                {"id": r["id"], "value": llm.complete_json(r["system"], r["user"], r["schema_name"], r["schema"]), "error": None}
            )
        except LlmError as e:
            out.append({"id": r["id"], "value": None, "error": e.code})
    return out


def _batch_timing() -> tuple[float, float]:
    """BATCH_POLL_SECONDS (default 10) and BATCH_TIMEOUT_SECONDS (default 24 h, the providers' window)."""
    return float(os.environ.get("BATCH_POLL_SECONDS", "10")), float(os.environ.get("BATCH_TIMEOUT_SECONDS", "86400"))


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

        # Any: the SDK is imported lazily, and tests inject a client pointed at a fake server
        self._client: Any = client or Anthropic()  # reads ANTHROPIC_API_KEY
        self._model = model or DEFAULT_MODELS["anthropic"]
        self._max_tokens = max_tokens

    def complete_json(self, system: str, user: str, schema_name: str, schema: Json) -> Json:
        logger.info("anthropic %s -> %s", self._model, schema_name)
        with observe("anthropic", self._model, "chat", schema_name) as usage:
            response = self._client.messages.create(
                model=self._model,
                max_tokens=self._max_tokens,
                system=system,
                messages=[{"role": "user", "content": user}],
                output_config={"format": {"type": "json_schema", "schema": schema}},
                **_anthropic_cache(),
            )
            usage.set(*_anthropic_usage(response.usage))
        if response.stop_reason in ("max_tokens", "refusal"):
            raise LlmError(f"{schema_name}: stop_reason={response.stop_reason}", code=response.stop_reason)
        text = next((block.text for block in response.content if block.type == "text"), None)
        if text is None:
            raise LlmError(f"{schema_name}: no text block in response")
        return json.loads(text)

    def complete_json_batch(self, requests: list[Json]) -> list[Json]:
        """Message Batches API: one batch, polled until it has ended, results matched by custom_id (r0, r1, ...)."""
        poll, timeout = _batch_timing()
        schema_name = requests[0]["schema_name"] if requests else ""
        logger.info("anthropic %s -> batch of %d (%s)", self._model, len(requests), schema_name)
        with observe("anthropic", self._model, "chat", f"batch:{schema_name}") as usage:
            batch = self._client.messages.batches.create(
                requests=[
                    {
                        "custom_id": f"r{i}",
                        "params": {
                            "model": self._model,
                            "max_tokens": self._max_tokens,
                            "system": r["system"],
                            "messages": [{"role": "user", "content": r["user"]}],
                            "output_config": {"format": {"type": "json_schema", "schema": r["schema"]}},
                            **_anthropic_cache(),
                        },
                    }
                    for i, r in enumerate(requests)
                ]
            )
            deadline = time.monotonic() + timeout
            while batch.processing_status != "ended":
                if time.monotonic() > deadline:
                    raise LlmError(f"batch {batch.id} did not end within {timeout:.0f}s", code="timeout")
                time.sleep(poll)
                batch = self._client.messages.batches.retrieve(batch.id)
            by_id: dict[str, Json] = {}
            totals = [0, 0, 0, 0]
            for item in self._client.messages.batches.results(batch.id):
                if item.result.type != "succeeded":
                    by_id[item.custom_id] = {"value": None, "error": item.result.type}
                    continue
                message = item.result.message
                for k, v in enumerate(_anthropic_usage(message.usage)):
                    totals[k] += v
                text = next((b.text for b in message.content if b.type == "text"), None)
                by_id[item.custom_id] = (
                    {"value": json.loads(text), "error": None} if text else {"value": None, "error": "llm_error"}
                )
            usage.set(*totals)
        return [{"id": r["id"], **by_id.get(f"r{i}", {"value": None, "error": "missing"})} for i, r in enumerate(requests)]

    def chat(self, system: str, messages: list[Message], tools: list[Json] | None = None) -> Turn:
        logger.info("anthropic %s -> chat (%d messages)", self._model, len(messages))
        kwargs: dict[str, Any] = {}
        if tools:
            kwargs["tools"] = [
                {"name": t["name"], "description": t["description"], "input_schema": t["input_schema"]} for t in tools
            ]
        with observe("anthropic", self._model, "chat") as usage:
            response = self._client.messages.create(
                model=self._model,
                max_tokens=self._max_tokens,
                system=system,
                messages=_to_anthropic(messages),
                **kwargs,
                **_anthropic_cache(),
            )
            usage.set(*_anthropic_usage(response.usage))
        if response.stop_reason in ("max_tokens", "refusal"):
            raise LlmError(f"chat: stop_reason={response.stop_reason}", code=response.stop_reason)
        texts = [block.text for block in response.content if block.type == "text"]
        calls = [
            {"id": block.id, "name": block.name, "arguments": dict(block.input)}
            for block in response.content
            if block.type == "tool_use"
        ]
        return {"text": "".join(texts) if texts else None, "tool_calls": calls}

    def stream_text(self, system: str, messages: list[Message]) -> Iterator[str]:
        with (
            observe("anthropic", self._model, "chat") as usage,
            self._client.messages.stream(
                model=self._model,
                max_tokens=self._max_tokens,
                system=system,
                messages=_to_anthropic(messages),
                **_anthropic_cache(),
            ) as stream,
        ):
            yield from stream.text_stream
            final = stream.get_final_message()
            usage.set(*_anthropic_usage(final.usage))

    def embed(self, texts: list[str]) -> list[list[float]]:
        raise LlmError(
            "Anthropic has no embeddings API: set EMBEDDING_PROVIDER=openai, ollama or hash", code="embeddings_unsupported"
        )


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
                {"type": "tool_use", "id": c["id"], "name": c["name"], "input": c["arguments"]} for c in message["tool_calls"]
            ]
            out.append({"role": "assistant", "content": blocks})
        else:
            out.append({"role": message["role"], "content": message["content"]})
    return out


class OpenAIClient:
    """OpenAI via the Responses API: strict JSON schema output and function calling."""

    def __init__(self, model: str | None = None, client: Any = None, embedding_model: str | None = None) -> None:
        from openai import OpenAI

        self._client: Any = client or OpenAI()  # reads OPENAI_API_KEY
        self._model = model or DEFAULT_MODELS["openai"]
        self._embedding_model = embedding_model or os.environ.get("EMBEDDING_MODEL") or DEFAULT_EMBEDDING_MODELS["openai"]

    def embed(self, texts: list[str]) -> list[list[float]]:
        logger.info("openai %s -> embed (%d texts)", self._embedding_model, len(texts))
        with observe("openai", self._embedding_model, "embeddings") as usage:
            response = self._client.embeddings.create(model=self._embedding_model, input=texts)
            usage.set(response.usage.prompt_tokens if response.usage else None, 0)
        return [list(item.embedding) for item in sorted(response.data, key=lambda d: d.index)]

    def stream_text(self, system: str, messages: list[Message]) -> Iterator[str]:
        with observe("openai", self._model, "chat") as usage:
            events = self._client.responses.create(
                model=self._model, instructions=system, input=_to_openai(messages), stream=True
            )
            for event in events:
                if event.type == "response.output_text.delta":
                    yield event.delta
                elif event.type == "response.completed":
                    usage.set(*_openai_usage(event.response))

    def complete_json(self, system: str, user: str, schema_name: str, schema: Json) -> Json:
        logger.info("openai %s -> %s", self._model, schema_name)
        with observe("openai", self._model, "chat", schema_name) as usage:
            response = self._client.responses.create(
                model=self._model,
                instructions=system,
                input=user,
                text={"format": {"type": "json_schema", "name": schema_name, "schema": schema, "strict": True}},
            )
            usage.set(*_openai_usage(response))
        if not response.output_text:
            raise LlmError(f"{schema_name}: empty output (status={response.status})")
        return json.loads(response.output_text)

    def complete_json_batch(self, requests: list[Json]) -> list[Json]:
        """Batch API: a JSONL file of /v1/responses requests, one batch, polled, output file matched by custom_id."""
        poll, timeout = _batch_timing()
        schema_name = requests[0]["schema_name"] if requests else ""
        logger.info("openai %s -> batch of %d (%s)", self._model, len(requests), schema_name)
        lines = [
            json.dumps(
                {
                    "custom_id": f"r{i}",
                    "method": "POST",
                    "url": "/v1/responses",
                    "body": {
                        "model": self._model,
                        "instructions": r["system"],
                        "input": r["user"],
                        "text": {
                            "format": {"type": "json_schema", "name": r["schema_name"], "schema": r["schema"], "strict": True}
                        },
                    },
                }
            )
            for i, r in enumerate(requests)
        ]
        with observe("openai", self._model, "chat", f"batch:{schema_name}") as usage:
            upload = self._client.files.create(file=("batch.jsonl", "\n".join(lines).encode()), purpose="batch")
            batch = self._client.batches.create(input_file_id=upload.id, endpoint="/v1/responses", completion_window="24h")
            deadline = time.monotonic() + timeout
            while batch.status not in ("completed", "failed", "expired", "cancelled"):
                if time.monotonic() > deadline:
                    raise LlmError(f"batch {batch.id} did not finish within {timeout:.0f}s", code="timeout")
                time.sleep(poll)
                batch = self._client.batches.retrieve(batch.id)
            by_id: dict[str, Json] = {}
            totals = [0, 0, 0]
            for file_id in (batch.output_file_id, batch.error_file_id):
                if not file_id:
                    continue
                for line in self._client.files.content(file_id).text.splitlines():
                    if not line.strip():
                        continue
                    item = json.loads(line)
                    response = item.get("response") or {}
                    body = response.get("body") or {}
                    if item.get("error") or response.get("status_code") != 200:
                        by_id[item["custom_id"]] = {"value": None, "error": "errored"}
                        continue
                    u = body.get("usage") or {}
                    totals[0] += u.get("input_tokens", 0)
                    totals[1] += u.get("output_tokens", 0)
                    totals[2] += (u.get("input_tokens_details") or {}).get("cached_tokens", 0)
                    text = "".join(
                        c.get("text", "")
                        for o in body.get("output", [])
                        if o.get("type") == "message"
                        for c in o.get("content", [])
                        if c.get("type") == "output_text"
                    )
                    by_id[item["custom_id"]] = (
                        {"value": json.loads(text), "error": None} if text else {"value": None, "error": "llm_error"}
                    )
            usage.set(totals[0], totals[1], totals[2])
        return [
            {
                "id": r["id"],
                **by_id.get(f"r{i}", {"value": None, "error": batch.status if batch.status != "completed" else "missing"}),
            }
            for i, r in enumerate(requests)
        ]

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
        with observe("openai", self._model, "chat") as usage:
            response = self._client.responses.create(model=self._model, instructions=system, input=_to_openai(messages), **kwargs)
            usage.set(*_openai_usage(response))
        calls = [
            {"id": item.call_id, "name": item.name, "arguments": json.loads(item.arguments)}
            for item in response.output
            if item.type == "function_call"
        ]
        return {"text": response.output_text or None, "tool_calls": calls}


def _openai_usage(response: Any) -> tuple[int | None, int | None, int | None, None]:
    """OpenAI caches long prompt prefixes automatically; cached_tokens is part of input_tokens."""
    usage = getattr(response, "usage", None)
    if not usage:
        return None, None, None, None
    details = getattr(usage, "input_tokens_details", None)
    return usage.input_tokens, usage.output_tokens, getattr(details, "cached_tokens", None), None


def prompt_cache_enabled() -> bool:
    """PROMPT_CACHE=off disables explicit prompt caching (Anthropic); on by default."""
    return os.environ.get("PROMPT_CACHE", "on").lower() not in ("off", "false", "0")


def _anthropic_cache() -> dict[str, Any]:
    """Automatic caching: one top-level marker, the API caches up to the last cacheable block and moves it forward
    as the conversation grows. Prompts below the model's minimum (e.g. 512 tokens) are simply not cached."""
    return {"cache_control": {"type": "ephemeral"}} if prompt_cache_enabled() else {}


def _anthropic_usage(usage: Any) -> tuple[int, int, int, int]:
    """Anthropic's input_tokens excludes cache reads and writes; the neutral total includes them."""
    read = getattr(usage, "cache_read_input_tokens", None) or 0
    write = getattr(usage, "cache_creation_input_tokens", None) or 0
    return usage.input_tokens + read + write, usage.output_tokens, read, write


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


class OllamaClient:
    """Local models via Ollama's native /api/chat: JSON schema in `format`, function tools. Plain HTTP, no SDK."""

    def __init__(
        self, model: str | None = None, host: str | None = None, timeout: float = 300.0, embedding_model: str | None = None
    ) -> None:
        self._model = model or DEFAULT_MODELS["ollama"]
        self._embedding_model = embedding_model or os.environ.get("EMBEDDING_MODEL") or DEFAULT_EMBEDDING_MODELS["ollama"]
        self._host = _ollama_host(host or os.environ.get("OLLAMA_HOST") or DEFAULT_OLLAMA_HOST)
        self._api_key = os.environ.get("OLLAMA_API_KEY")  # only for ollama.com, a local server needs none
        self._timeout = timeout
        self._think = _ollama_think(os.environ.get("OLLAMA_THINK"))
        self._call_ids = 0

    def complete_json(self, system: str, user: str, schema_name: str, schema: Json) -> Json:
        logger.info("ollama %s -> %s", self._model, schema_name)
        with observe("ollama", self._model, "chat", schema_name) as usage:
            message = self._post(
                {
                    "model": self._model,
                    "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
                    "format": schema,
                    "stream": False,
                },
                schema_name,
                usage,
            )
        if not message.get("content"):
            raise LlmError(f"{schema_name}: empty output")
        try:
            return json.loads(message["content"])
        except json.JSONDecodeError as e:
            raise LlmError(f"{schema_name}: output is not JSON") from e

    def complete_json_batch(self, requests: list[Json]) -> list[Json]:
        return sequential_batch(self, requests)  # no batch API; local models cost nothing per token anyway

    def chat(self, system: str, messages: list[Message], tools: list[Json] | None = None) -> Turn:
        logger.info("ollama %s -> chat (%d messages)", self._model, len(messages))
        body: Json = {
            "model": self._model,
            "messages": [{"role": "system", "content": system}, *_to_ollama(messages)],
            "stream": False,
        }
        if tools:
            body["tools"] = [
                {
                    "type": "function",
                    "function": {"name": t["name"], "description": t["description"], "parameters": t["input_schema"]},
                }
                for t in tools
            ]
        with observe("ollama", self._model, "chat") as usage:
            message = self._post(body, "chat", usage)
        calls = []
        for call in message.get("tool_calls") or []:
            # Ollama's tool calls carry no id; the neutral format needs one to pair results with calls
            self._call_ids += 1
            function = call["function"]
            arguments = function.get("arguments") or {}
            if isinstance(arguments, str):
                arguments = json.loads(arguments)
            calls.append({"id": f"ollama_call_{self._call_ids}", "name": function["name"], "arguments": arguments})
        return {"text": message.get("content") or None, "tool_calls": calls}

    def embed(self, texts: list[str]) -> list[list[float]]:
        logger.info("ollama %s -> embed (%d texts)", self._embedding_model, len(texts))
        with observe("ollama", self._embedding_model, "embeddings") as usage:
            payload = self._request("/api/embed", {"model": self._embedding_model, "input": texts}, "embed")
            usage.set(payload.get("prompt_eval_count"), 0)
        return [list(map(float, v)) for v in payload.get("embeddings") or []]

    def stream_text(self, system: str, messages: list[Message]) -> Iterator[str]:
        """POST /api/chat with stream: true; Ollama answers with one JSON object per line."""
        body: Json = {
            "model": self._model,
            "messages": [{"role": "system", "content": system}, *_to_ollama(messages)],
            "stream": True,
        }
        if self._think is not None:
            body["think"] = self._think
        with observe("ollama", self._model, "chat") as usage:
            response = self._open("/api/chat", body, "stream")
            with response:
                for line in response:
                    if not line.strip():
                        continue
                    chunk = json.loads(line)
                    if chunk.get("error"):
                        raise LlmError(f"Ollama: {chunk['error']}", code="stream_error")
                    text = (chunk.get("message") or {}).get("content")
                    if text:
                        yield text
                    if chunk.get("done"):
                        usage.set(chunk.get("prompt_eval_count"), chunk.get("eval_count"))

    def _post(self, body: Json, what: str, usage: Any) -> Json:
        if self._think is not None:
            body["think"] = self._think
        payload = self._request("/api/chat", body, what)
        usage.set(payload.get("prompt_eval_count"), payload.get("eval_count"))
        if payload.get("done_reason") == "length":
            raise LlmError(f"{what}: output hit the length limit", code="max_tokens")
        return payload.get("message") or {}

    def _request(self, path: str, body: Json, what: str) -> Json:
        with self._open(path, body, what) as response:
            return json.loads(response.read())

    def _open(self, path: str, body: Json, what: str) -> Any:
        """POST and return the open response; HTTP and connection errors become LlmError."""
        headers = {"content-type": "application/json"}
        if self._api_key:
            headers["authorization"] = f"Bearer {self._api_key}"
        request = urllib.request.Request(f"{self._host}{path}", json.dumps(body).encode(), headers, method="POST")
        try:
            return urllib.request.urlopen(request, timeout=self._timeout)
        except urllib.error.HTTPError as e:
            model = self._embedding_model if path == "/api/embed" else self._model
            raise _ollama_http_error(e.code, e.read().decode("utf-8", "replace"), model) from e
        except TimeoutError as e:
            raise LlmError(f"{what}: Ollama timed out after {self._timeout}s", code="timeout", retryable=True) from e
        except urllib.error.URLError as e:
            if isinstance(e.reason, TimeoutError):
                raise LlmError(f"{what}: Ollama timed out", code="timeout", retryable=True) from e
            raise LlmError(f"Ollama not reachable at {self._host} (is `ollama serve` running?)", code="unreachable") from e


def _ollama_think(value: str | None) -> bool | str | None:
    """OLLAMA_THINK: unset = model default, true/false, or a model-defined level such as "low"."""
    if not value:
        return None
    return {"true": True, "false": False}.get(value.lower(), value)


def _ollama_host(host: str) -> str:
    host = host.rstrip("/")
    return host if host.startswith(("http://", "https://")) else f"http://{host}"


def _ollama_http_error(status: int, text: str, model: str) -> LlmError:
    try:
        detail = json.loads(text).get("error", text)
    except (json.JSONDecodeError, AttributeError):
        detail = text
    if status == 404:
        return LlmError(f"Ollama: {detail} (try `ollama pull {model}`)", code="model_not_found")
    if status == 429:
        return LlmError(f"Ollama: {detail}", code="rate_limited", retryable=True)
    if status >= 500:
        return LlmError(f"Ollama: {detail}", code="overloaded", retryable=True)
    return LlmError(f"Ollama: HTTP {status}: {detail}", code=f"http_{status}")


def _to_ollama(messages: list[Message]) -> list[Json]:
    """Neutral messages -> Ollama: tool calls as {function: {name, arguments}}, tool results carry the tool's name."""
    out: list[Json] = []
    names: dict[str, str] = {}
    for message in messages:
        if message["role"] == "tool":
            out.append({"role": "tool", "content": message["content"], "tool_name": names.get(message["tool_call_id"], "")})
        elif message.get("tool_calls"):
            names = {c["id"]: c["name"] for c in message["tool_calls"]}
            out.append(
                {
                    "role": "assistant",
                    "content": message.get("content") or "",
                    "tool_calls": [{"function": {"name": c["name"], "arguments": c["arguments"]}} for c in message["tool_calls"]],
                }
            )
        else:
            out.append({"role": message["role"], "content": message["content"]})
    return out


class HashEmbedder:
    """Deterministic, offline embeddings: feature hashing of tokens. Not semantic; for tests and offline demos.

    Each token (see text.tokenize) is hashed with FNV-1a 32; index = h % dim, sign = -1 if bit 16 of h is set,
    else +1. The vector is L2-normalised (all zeros stays zeros).
    """

    def __init__(self, dim: int = HASH_EMBEDDING_DIM) -> None:
        self._dim = dim

    def embed(self, texts: list[str]) -> list[list[float]]:
        vectors = []
        for text in texts:
            v = [0.0] * self._dim
            for token in tokenize(text):
                h = fnv1a32(token)
                v[h % self._dim] += -1.0 if (h >> 16) & 1 else 1.0
            norm = sum(x * x for x in v) ** 0.5
            vectors.append([x / norm for x in v] if norm else v)
        return vectors


class WithEmbeddings:
    """Chat and structured output from one provider, embeddings from another (created on first use)."""

    def __init__(self, llm: LlmClient, make_embedder: Callable[[], Embedder]) -> None:
        self._llm = llm
        self._make_embedder = make_embedder
        self._embedder: Embedder | None = None

    def complete_json(self, system: str, user: str, schema_name: str, schema: Json) -> Json:
        return self._llm.complete_json(system, user, schema_name, schema)

    def chat(self, system: str, messages: list[Message], tools: list[Json] | None = None) -> Turn:
        return self._llm.chat(system, messages, tools)

    def stream_text(self, system: str, messages: list[Message]) -> Iterator[str]:
        return self._llm.stream_text(system, messages)

    def complete_json_batch(self, requests: list[Json]) -> list[Json]:
        return self._llm.complete_json_batch(requests)

    def embed(self, texts: list[str]) -> list[list[float]]:
        if self._embedder is None:
            self._embedder = self._make_embedder()
        return self._embedder.embed(texts)


class MockClient:
    """Replays canned responses: by schema name for complete_json, under "chat" for chat.

    A list is replayed item by item. An item {"$error": code} raises LlmError(code);
    overloaded, rate_limited and timeout are retryable.
    """

    def __init__(self, responses: dict[str, Any]) -> None:
        self._queues = {name: deque(value if isinstance(value, list) else [value]) for name, value in responses.items()}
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

    def complete_json_batch(self, requests: list[Json]) -> list[Json]:
        """Replays like complete_json, request by request (so batch and non-batch runs share fixtures)."""
        return sequential_batch(self, requests)

    def chat(self, system: str, messages: list[Message], tools: list[Json] | None = None) -> Turn:
        self.calls.append(("chat", system, json.loads(json.dumps(messages))))
        return self._next("chat")

    def stream_text(self, system: str, messages: list[Message]) -> Iterator[str]:
        """Replays mock["stream"]: one list of text chunks per call."""
        self.calls.append(("stream", system, json.loads(json.dumps(messages))))
        yield from self._next("stream")

    def embed(self, texts: list[str]) -> list[list[float]]:
        """Always the hash embedder: fixtures stay small and deterministic."""
        self.calls.append(("embed", "", list(texts)))
        return HashEmbedder().embed(texts)


def create_embedder(provider: str) -> Embedder:
    """EMBEDDING_PROVIDER: openai | ollama | hash. EMBEDDING_MODEL overrides the model."""
    provider = provider.lower()
    if provider == "openai":
        return OpenAIClient()
    if provider == "ollama":
        return OllamaClient()
    if provider == "hash":
        return HashEmbedder()
    raise ValueError(f"Unknown EMBEDDING_PROVIDER '{provider}' (use openai, ollama or hash)")


def create_client(provider: str | None = None, model: str | None = None) -> LlmClient:
    provider = (provider or os.environ.get("LLM_PROVIDER", "anthropic")).lower()
    model = model or os.environ.get("LLM_MODEL")
    client: LlmClient
    if provider == "anthropic":
        client = AnthropicClient(model)
    elif provider == "openai":
        client = OpenAIClient(model)
    elif provider == "ollama":
        client = OllamaClient(model)
    else:
        raise ValueError(f"Unknown LLM_PROVIDER '{provider}' (use anthropic, openai or ollama; mock is for tests)")
    # Embeddings: EMBEDDING_PROVIDER if set, else the chat provider; Anthropic has none, so it falls back to OpenAI
    embedding_provider = (os.environ.get("EMBEDDING_PROVIDER") or ("openai" if provider == "anthropic" else provider)).lower()
    if embedding_provider != provider:
        return WithEmbeddings(client, lambda: create_embedder(embedding_provider))
    return client
