"""The HTTP server against the shared contract: listing, runs, errors and Server-Sent Events."""

from __future__ import annotations

import json
import threading
import urllib.error
import urllib.request
from collections.abc import Iterator
from contextlib import contextmanager

from cookbook.assets import Recipe
from cookbook.llm import LlmClient, MockClient
from cookbook.server import Guard, create_server


@contextmanager
def serve(factory) -> Iterator[str]:  # type: ignore[no-untyped-def]
    server = create_server(0, llm_factory=factory)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        yield f"http://127.0.0.1:{server.server_address[1]}/api/recipes"
    finally:
        server.shutdown()


def call(url: str, body: bytes | None = None) -> tuple[int, str, str]:
    req = urllib.request.Request(url, data=body, method="POST" if body is not None else "GET")
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, r.headers["content-type"], r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.headers["content-type"], e.read().decode()


def fixture_client(recipe_id: str) -> LlmClient:
    path = "workflows/03-parallelization" if recipe_id == "03-parallelization" else "building-blocks/08-streaming"
    return MockClient(Recipe(path).cases()[0]["mock"])


def test_lists_recipes_runs_one_and_maps_errors() -> None:
    with serve(fixture_client) as url:
        status, _, text = call(url)
        recipes = json.loads(text)
        assert status == 200 and recipes[0]["id"] == "01-prompt-chaining" and "today" not in recipes[0]["input_example"]
        assert [r["id"] for r in recipes if r["streams"]] == ["bb-08-streaming"]
        case = Recipe("workflows/03-parallelization").cases()[0]
        status, _, text = call(f"{url}/03-parallelization/run", json.dumps(case["input"]).encode())
        assert status == 200 and json.loads(text)["valid"] is True
        assert call(f"{url}/03-parallelization/run", b"{")[0] == 400
        assert call(f"{url}/99-nope/run", b"{}")[0] == 404


def test_streams_deltas_then_done() -> None:
    with serve(lambda _: MockClient({"stream": [["Hel", "lo"]]})) as url:
        status, ctype, text = call(f"{url}/bb-08-streaming/stream", b'{"prompt": "hi"}')
    assert status == 200 and ctype.startswith("text/event-stream")
    assert text == (
        'event: delta\ndata: {"text":"Hel"}\n\n'
        'event: delta\ndata: {"text":"lo"}\n\n'
        'event: done\ndata: {"result":{"answer":"Hello","chunks":2}}\n\n'
    )


def test_provider_error_before_the_first_delta_is_a_502() -> None:
    with serve(lambda _: MockClient({"stream": [{"$error": "overloaded"}]})) as url:
        assert call(f"{url}/bb-08-streaming/stream", b'{"prompt": "hi"}')[0] == 502


def call_with(url: str, body: bytes | None = None, headers: dict[str, str] | None = None) -> tuple[int, dict[str, str]]:
    req = urllib.request.Request(url, data=body, method="POST" if body is not None else "GET", headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, dict(r.headers)
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers)


@contextmanager
def serve_guarded(guard: Guard) -> Iterator[str]:
    server = create_server(0, llm_factory=fixture_client, guard=guard)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        yield f"http://127.0.0.1:{server.server_address[1]}/api/recipes"
    finally:
        server.shutdown()


def test_requires_the_bearer_token_when_api_token_is_set() -> None:
    with serve_guarded(Guard(token="s3cret", per_minute=0)) as url:
        status, headers = call_with(url)
        assert status == 401 and headers["www-authenticate"] == "Bearer"
        assert call_with(url, headers={"authorization": "Bearer wrong!"})[0] == 401
        assert call_with(url, headers={"authorization": "Bearer s3cret"})[0] == 200


def test_limits_posts_per_client_and_minute() -> None:
    body = json.dumps(Recipe("workflows/03-parallelization").cases()[0]["input"]).encode()
    with serve_guarded(Guard(token="", per_minute=2, now=lambda: 90.0)) as url:  # 30 s into minute 1
        assert call_with(f"{url}/03-parallelization/run", body)[0] == 200
        assert call_with(f"{url}/03-parallelization/run", body)[0] == 200
        status, headers = call_with(f"{url}/03-parallelization/run", body)
        assert status == 429 and headers["retry-after"] == "30"
        assert call_with(url)[0] == 200
