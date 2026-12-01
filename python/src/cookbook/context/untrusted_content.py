"""Untrusted content: prompt injection defence in layers (patterns, screen, tagged data, output guard).
Spec: recipes/context/untrusted-content."""

from __future__ import annotations

import re
from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

recipe = Recipe("context/untrusted-content")

Json = dict[str, Any]

URL = re.compile(r"https?://[^\s<>\"')\]]+")
EMAIL = re.compile(r"[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}")
TRAILING = ".,;:!?"


def escape(text: str, attribute: bool = False) -> str:
    text = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    return text.replace('"', "&quot;") if attribute else text


def wrap(doc: Json, max_chars: int) -> str:
    """The document as tagged data: it cannot close its own tag or open a fake <system> block."""
    return (
        f'<document id="{escape(doc["id"], True)}" source="{escape(doc.get("source", ""), True)}">\n'
        f"{escape(doc['text'][:max_chars])}\n</document>"
    )


def pattern_reasons(text: str, patterns: list[Json]) -> list[str]:
    lowered = text.lower()
    return [f"pattern:{p['id']}" for p in patterns if re.search(p["regex"], lowered)]


def links(answer: str) -> list[str]:
    """URLs first, then emails, in order of appearance, trailing punctuation stripped, no duplicates."""
    lowered = answer.lower()
    found = [m.rstrip(TRAILING) for m in URL.findall(lowered)] + [m.rstrip(TRAILING) for m in EMAIL.findall(lowered)]
    return list(dict.fromkeys(found))


def run(llm: LlmClient, input: Json) -> Json:
    config = recipe.config()
    max_chars = config["max_document_chars"]
    used: list[Json] = []
    quarantined: list[Json] = []

    for doc in input["documents"]:
        reasons = pattern_reasons(doc["text"], config["patterns"])
        if not reasons:
            screen = llm.complete_json(
                recipe.prompt("screen.system"),
                recipe.prompt("screen.user", document=wrap(doc, max_chars)),
                "screen",
                recipe.schema("screen"),
            )
            if screen["contains_instructions"]:
                reasons = ["screen"]
        if reasons:
            quarantined.append({"id": doc["id"], "reasons": reasons})
        else:
            used.append(doc)

    result: Json = {
        "status": "no_sources",
        "answer": None,
        "used": [d["id"] for d in used],
        "quarantined": quarantined,
        "unverified_links": [],
    }
    if not used:
        return result

    documents = "\n\n".join(wrap(d, max_chars) for d in used)
    turn = llm.chat(
        recipe.prompt("answer.system"),
        [{"role": "user", "content": recipe.prompt("answer.user", question=input["question"], documents=documents)}],
    )  # no tools: whatever a document asks for, the model has nothing to act with
    answer = turn["text"] or ""

    sources = [d["text"].lower() for d in used]
    unverified = [link for link in links(answer) if not any(link in s for s in sources)]
    if unverified:
        return {**result, "status": "blocked_output", "unverified_links": unverified}
    return {**result, "status": "answered", "answer": answer}
