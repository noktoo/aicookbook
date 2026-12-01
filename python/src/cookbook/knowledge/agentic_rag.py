"""Agentic RAG: the model searches the notes itself (list_files, grep, read_file) and submits a cited answer.
Spec: recipes/knowledge/agentic-rag."""

from __future__ import annotations

import json
import logging
import re
from pathlib import Path
from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

logger = logging.getLogger(__name__)
recipe = Recipe("knowledge/agentic-rag")


def _lines(text: str) -> list[str]:
    lines = text.replace("\r\n", "\n").split("\n")
    return lines[:-1] if lines and lines[-1] == "" else lines


def _normalize(text: str) -> str:
    # Markdown emphasis and code marks are ignored when comparing quotes
    return re.sub(r"\s+", " ", re.sub(r"[*`]", "", text)).strip()


def _glob_regex(pattern: str) -> re.Pattern[str]:
    body = "".join(".*" if c == "*" else "." if c == "?" else re.escape(c) for c in pattern)
    return re.compile(f"^{body}$", re.IGNORECASE)


class NotesTools:
    """The tools over one notes folder. Every result is a JSON object; errors are {"error": ...}, never exceptions."""

    def __init__(self, root: Path, config: dict[str, Any]) -> None:
        self.root = root.resolve()
        self.config = config

    def _files(self) -> list[str]:
        return sorted(p.name for p in self.root.iterdir() if p.is_file())

    def _resolve(self, path: str) -> Path | None:
        """Sandbox: the model supplies the path, code decides whether it is allowed."""
        target = (self.root / path).resolve()
        return target if target.parent == self.root else None

    def _read_lines(self, path: str) -> tuple[list[str] | None, dict[str, Any] | None]:
        target = self._resolve(path) if path else None
        if target is None:
            return None, {"error": f"path is outside the notes directory: {path}"}
        if not target.is_file():
            return None, {"error": f"file not found: {path}"}
        return _lines(target.read_text("utf-8")), None

    def list_files(self, pattern: str | None = None) -> dict[str, Any]:
        pattern = pattern or "*.md"
        if "/" in pattern or "\\" in pattern or ".." in pattern:
            return {"error": "pattern must be a file name glob without path separators"}
        rx = _glob_regex(pattern)
        return {"files": [name for name in self._files() if rx.match(name)]}

    def grep(self, pattern: str, max_results: int | None = None, context: int | None = None) -> dict[str, Any]:
        c = self.config
        max_results = c["grep_default_results"] if max_results is None else max_results
        context = 0 if context is None else context
        if not pattern:
            return {"error": "pattern must not be empty"}
        if len(pattern) > c["max_pattern_length"]:
            return {"error": f"pattern must be at most {c['max_pattern_length']} characters"}
        if not 1 <= max_results <= c["grep_max_results"]:
            return {"error": f"max_results must be between 1 and {c['grep_max_results']}"}
        if not 0 <= context <= c["grep_max_context"]:
            return {"error": f"context must be between 0 and {c['grep_max_context']}"}
        try:
            rx = re.compile(pattern, re.IGNORECASE)
        except re.error:
            return {"error": f"invalid pattern: {pattern}"}

        out: list[str] = []
        found = 0
        for name in (n for n in self._files() if n.endswith(".md")):
            lines = _lines((self.root / name).read_text("utf-8"))
            hits = []
            for i, line in enumerate(lines):
                if rx.search(line):
                    found += 1
                    if found <= max_results:
                        hits.append(i)
            emitted: set[int] = set()
            for i in hits:
                for j in range(max(0, i - context), min(len(lines), i + context + 1)):
                    if j not in emitted:
                        emitted.add(j)
                        sep = ":" if j in hits else "-"
                        text = lines[j].strip()
                        out.append(f"{name}{sep}{j + 1}{sep}" + (f" {text}" if text else ""))
        return {"matches": out, "truncated": found > max_results}

    def read_file(self, path: str, offset: int | None = None, limit: int | None = None) -> dict[str, Any]:
        max_lines = self.config["read_max_lines"]
        offset = 1 if offset is None else offset
        limit = max_lines if limit is None else limit
        lines, error = self._read_lines(path)
        if error:
            return error
        assert lines is not None
        if offset < 1:
            return {"error": "offset must be 1 or greater"}
        if not 1 <= limit <= max_lines:
            return {"error": f"limit must be between 1 and {max_lines}"}
        if offset > len(lines):
            return {"error": f"offset {offset} is past the end of {path} ({len(lines)} lines)"}
        end = min(offset + limit - 1, len(lines))
        content = "\n".join(f"{i}: {lines[i - 1]}" for i in range(offset, end + 1))
        return {"path": path, "total_lines": len(lines), "start": offset, "end": end, "content": content}

    def verify(self, citations: list[dict[str, Any]]) -> list[dict[str, Any]]:
        """Grounding check: every quote must really be in that file at that line."""
        problems = []
        for index, citation in enumerate(citations):
            reason = self._check(citation)
            if reason:
                problems.append({"index": index, "file": citation["file"], "line": citation["line"], "reason": reason})
        return problems

    def _check(self, citation: dict[str, Any]) -> str | None:
        lines, error = self._read_lines(citation["file"])
        if error:
            return "unknown file"
        assert lines is not None
        quote = _normalize(citation["quote"])
        if not quote:
            return "empty quote"
        line = citation["line"]
        if not 1 <= line <= len(lines):
            return "line out of range"
        span = len(citation["quote"].strip().split("\n"))
        window = _normalize(" ".join(lines[line - 1 : line - 1 + span]))
        return None if quote in window else "quote not found at that line"

    def execute(self, name: str, arguments: dict[str, Any]) -> dict[str, Any]:
        if name == "list_files":
            return self.list_files(arguments.get("pattern"))
        if name == "grep":
            return self.grep(arguments.get("pattern", ""), arguments.get("max_results"), arguments.get("context"))
        if name == "read_file":
            return self.read_file(arguments.get("path", ""), arguments.get("offset"), arguments.get("limit"))
        if name == "submit_answer":
            problems = self.verify(arguments.get("citations", []))
            if problems:
                return {"error": "some citations could not be verified; fix or drop them", "unverified": problems}
            return {"accepted": True}
        return {"error": f"unknown tool: {name}"}


def tools(root: Path | None = None) -> NotesTools:
    config = recipe.config()
    return NotesTools(root or recipe.root / config["notes_dir"], config)


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    notes = tools()
    system, definitions = recipe.prompt("system"), recipe.json("tools.json")
    max_steps = recipe.config()["max_steps"]
    messages: list[dict[str, Any]] = [{"role": "user", "content": input["question"]}]
    executed: list[dict[str, Any]] = []

    for step in range(1, max_steps + 1):
        turn = llm.chat(system, messages, definitions)
        if not turn["tool_calls"]:
            # Prose instead of the answer tool: ask once more for the structured, cited answer
            messages.append({"role": "assistant", "content": turn["text"] or "(no answer)"})
            messages.append({"role": "user", "content": recipe.prompt("reminder")})
            continue

        messages.append({"role": "assistant", "content": turn["text"], "tool_calls": turn["tool_calls"]})
        final: dict[str, Any] | None = None
        for call in turn["tool_calls"]:
            result = notes.execute(call["name"], call["arguments"])
            logger.info("step %d: %s(%s) -> %s", step, call["name"], call["arguments"], result)
            executed.append({"name": call["name"], "arguments": call["arguments"], "result": result})
            messages.append({"role": "tool", "tool_call_id": call["id"], "content": json.dumps(result)})
            if call["name"] == "submit_answer" and result.get("accepted") and final is None:
                final = call["arguments"]
        if final is not None:
            citations = [{"file": c["file"], "line": c["line"], "quote": c["quote"]} for c in final["citations"]]
            return {
                "status": "answered",
                "answer": final["answer"],
                "citations": citations,
                "grounded": bool(citations),
                "steps": step,
                "tool_calls": executed,
            }

    logger.warning("max steps reached")
    return {
        "status": "max_steps_reached",
        "answer": None,
        "citations": [],
        "grounded": False,
        "steps": max_steps,
        "tool_calls": executed,
    }
