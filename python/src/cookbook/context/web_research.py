"""Web research: internal handbook + web search + page fetch, with a domain allowlist and verified citations.
Spec: recipes/context/web-research."""

from __future__ import annotations

import json
import logging
import os
import re
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Protocol

from cookbook.agents.runtime import run_loop
from cookbook.assets import Recipe
from cookbook.knowledge.hybrid_retrieval import Bm25, chunk_markdown, rank
from cookbook.knowledge.hybrid_retrieval import recipe as hybrid_recipe
from cookbook.llm import LlmClient
from cookbook.text import tokenize

logger = logging.getLogger(__name__)
recipe = Recipe("context/web-research")

Json = dict[str, Any]

_SCRIPT_STYLE = re.compile(r"<(script|style)\b[^>]*>[\s\S]*?</\1\s*>", re.IGNORECASE)
_COMMENT = re.compile(r"<!--[\s\S]*?-->")
_BREAK = re.compile(
    r"<br\s*/?>|</(p|div|h[1-6]|li|tr|title|article|section|main|nav|header|footer|ul|ol|table)\s*>", re.IGNORECASE
)
_TAG = re.compile(r"<[^>]*>")
_TITLE = re.compile(r"<title[^>]*>([\s\S]*?)</title\s*>", re.IGNORECASE)
_SPACES = re.compile(r"[ \t\r\f\v]+")
_ENTITIES = [("&nbsp;", " "), ("&lt;", "<"), ("&gt;", ">"), ("&quot;", '"'), ("&#39;", "'"), ("&amp;", "&")]


def html_to_text(html: str) -> str:
    """Scripts, styles and comments removed; block ends become line breaks; tags removed; a few entities decoded."""
    text = _BREAK.sub("\n", _COMMENT.sub(" ", _SCRIPT_STYLE.sub(" ", html)))
    text = _TAG.sub("", text)
    for entity, char in _ENTITIES:
        text = text.replace(entity, char)
    lines = (_SPACES.sub(" ", line).strip() for line in text.split("\n"))
    return "\n".join(line for line in lines if line)


def page_title(html: str) -> str:
    match = _TITLE.search(html)
    return html_to_text(match.group(1)) if match else ""


def normalize(text: str) -> str:
    return re.sub(r"\s+", " ", re.sub(r"[*`]", "", text)).strip()


class WebBackend(Protocol):
    def search(self, query: str, count: int) -> list[Json]: ...

    def fetch(self, url: str) -> str: ...


class PageNotFound(Exception):
    pass


class OfflineWeb:
    """A fixed snapshot of a few pages (web/pages.json): deterministic tests and demos without network or keys."""

    def __init__(self) -> None:
        self.pages: dict[str, Json] = recipe.json("web/pages.json")
        stopwords = set(hybrid_recipe.config()["stopwords"])
        self._urls = sorted(self.pages)
        self._texts = {u: html_to_text(self.pages[u]["html"]) for u in self._urls}
        self._terms = lambda text: [t for t in tokenize(text) if t not in stopwords]
        config = hybrid_recipe.config()["bm25"]
        self._bm25 = Bm25([self._terms(self._texts[u]) for u in self._urls], **config)

    def search(self, query: str, count: int) -> list[Json]:
        ranked = rank(self._urls, self._bm25.scores(self._terms(query)), positive_only=True)[:count]
        return [{"title": self.pages[u]["title"], "url": u, "snippet": self._texts[u][:200]} for u in ranked]

    def fetch(self, url: str) -> str:
        if url not in self.pages:
            raise PageNotFound(url)
        return self.pages[url]["html"]


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args: Any, **kwargs: Any) -> None:  # a redirect could leave the allowlist
        return None


class LiveWeb:
    """Real HTTP fetches and Brave Search (BRAVE_API_KEY). Redirects are not followed; size and time are capped."""

    def __init__(self, timeout: float, max_bytes: int) -> None:
        self.timeout, self.max_bytes = timeout, max_bytes
        self.opener = urllib.request.build_opener(_NoRedirect)

    def search(self, query: str, count: int) -> list[Json]:
        key = os.environ.get("BRAVE_API_KEY")
        if not key:
            raise RuntimeError("web_search needs BRAVE_API_KEY (or WEB_BACKEND=offline)")
        url = "https://api.search.brave.com/res/v1/web/search?" + urllib.parse.urlencode({"q": query, "count": count})
        request = urllib.request.Request(url, headers={"Accept": "application/json", "X-Subscription-Token": key})
        with self.opener.open(request, timeout=self.timeout) as response:
            data = json.loads(response.read())
        return [
            {"title": r.get("title", ""), "url": r.get("url", ""), "snippet": html_to_text(r.get("description", ""))}
            for r in (data.get("web") or {}).get("results", [])
        ]

    def fetch(self, url: str) -> str:
        request = urllib.request.Request(url, headers={"User-Agent": "polyglot-ai-cookbook/1.0"})
        try:
            with self.opener.open(request, timeout=self.timeout) as response:
                return response.read(self.max_bytes).decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            if e.code == 404:
                raise PageNotFound(url) from e
            raise


class Research:
    """The tools of one research run: handbook search, web search and fetch, and the citation check."""

    def __init__(self, web: WebBackend) -> None:
        self.config = recipe.config()
        env_domains = os.environ.get("WEB_ALLOWED_DOMAINS")
        self.allowed = [d.strip().lower() for d in env_domains.split(",")] if env_domains else self.config["allowed_domains"]
        self.web = web
        stopwords = set(hybrid_recipe.config()["stopwords"])
        self._terms = lambda text: [t for t in tokenize(text) if t not in stopwords]
        self.sections = chunk_markdown("handbook.md", (recipe.root / "handbook.md").read_text("utf-8"))
        self.by_id = {s.id: s for s in self.sections}
        self._bm25 = Bm25([self._terms(s.text) for s in self.sections], **hybrid_recipe.config()["bm25"])
        self.fetched: dict[str, str] = {}
        self.used_sections: list[str] = []

    def allowed_host(self, url: str) -> tuple[str | None, str | None]:
        """Egress control in code: https only, and the host must be an allowed domain or a subdomain of one."""
        if url[:8].lower() != "https://":
            return None, "only https URLs are allowed"
        try:
            host = (urllib.parse.urlsplit(url).hostname or "").lower()
        except ValueError:
            return None, f"invalid url: {url}"
        if not host:
            return None, f"invalid url: {url}"
        if not any(host == d or host.endswith("." + d) for d in self.allowed):
            return None, f"domain not allowed: {host}"
        return host, None

    def search_handbook(self, query: str) -> Json:
        ids = [s.id for s in self.sections]
        top = rank(ids, self._bm25.scores(self._terms(query)), positive_only=True)[: self.config["handbook_results"]]
        for sid in top:
            if sid not in self.used_sections:
                self.used_sections.append(sid)
        return {"sections": [{"id": sid, "title": self.by_id[sid].title, "text": self.by_id[sid].body} for sid in top]}

    def web_search(self, query: str) -> Json:
        try:
            results = self.web.search(query, self.config["search_results"])
        except Exception as e:
            return {"error": f"web search failed: {e}"}
        allowed = [r for r in results if self.allowed_host(r["url"])[0] is not None]
        return {"results": allowed, "filtered": len(results) - len(allowed)}

    def fetch_page(self, url: str) -> Json:
        _, problem = self.allowed_host(url)
        if problem:
            return {"error": problem}
        try:
            html = self.web.fetch(url)
        except PageNotFound:
            return {"error": f"page not found: {url}"}
        except Exception as e:
            return {"error": f"fetch failed: {e}"}
        text = html_to_text(html)
        limit = self.config["max_page_chars"]
        shown = text[:limit]
        self.fetched[url] = shown
        return {"url": url, "title": page_title(html), "text": shown, "truncated": len(text) > limit}

    def execute(self, name: str, args: Json) -> tuple[Json, str]:
        if name == "search_handbook":
            result = self.search_handbook(args.get("query", ""))
        elif name == "web_search":
            result = self.web_search(args.get("query", ""))
        elif name == "fetch_page":
            result = self.fetch_page(args.get("url", ""))
        else:
            return {"error": f"unknown tool: {name}"}, "blocked"
        return result, "blocked" if "error" in result else "executed"

    def verify(self, answer: Json) -> list[str]:
        """Grounding check: handbook quotes against the section, web quotes against a page fetched in this run."""
        problems = []
        for i, citation in enumerate(answer.get("citations", [])):
            quote, ref = normalize(citation["quote"]), citation["ref"]
            if not quote:
                problems.append(f"citation {i}: empty quote")
            elif citation["source"] == "handbook":
                section = self.by_id.get(ref)
                if section is None:
                    problems.append(f"citation {i}: unknown handbook section {ref}")
                elif quote not in normalize(section.text):
                    problems.append(f"citation {i}: quote not found in section {ref}")
            elif ref not in self.fetched:
                problems.append(f"citation {i}: page {ref} was not fetched in this run")
            elif quote not in normalize(self.fetched[ref]):
                problems.append(f"citation {i}: quote not found on page {ref}")
        return problems


def create_web() -> WebBackend:
    """WEB_BACKEND: offline (default; the snapshot in web/pages.json) or live (HTTP + Brave Search)."""
    config = recipe.config()
    if os.environ.get("WEB_BACKEND", "offline").lower() == "live":
        return LiveWeb(config["fetch_timeout_seconds"], config["max_fetch_bytes"])
    return OfflineWeb()


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    research = Research(create_web())
    tools = recipe.json("tools.json")
    outcome = run_loop(
        llm,
        recipe.prompt("system"),
        input["question"],
        tools,
        research.execute,
        research.config["max_steps"],
        finish="submit_answer",
        validate=research.verify,
        reminder=recipe.prompt("reminder"),
    )
    final = outcome["final"]
    citations = final["citations"] if final else []
    return {
        "status": outcome["status"],
        "answer": final["answer"] if final else None,
        "citations": citations,
        "grounded": bool(citations),
        "steps": outcome["steps"],
        "sources": {"handbook": research.used_sections, "web": list(research.fetched)},
        "tool_calls": outcome["tool_calls"],
    }
