"""Loads the shared, language-neutral recipe assets (prompts, schemas, config, fixtures)."""

from __future__ import annotations

import json
import os
import re
from datetime import date
from functools import cache
from pathlib import Path
from typing import Any

_DEFAULT_DIR = Path(__file__).resolve().parents[3] / "recipes"


def recipes_dir() -> Path:
    return Path(os.environ.get("COOKBOOK_RECIPES_DIR", _DEFAULT_DIR))


class Recipe:
    """Access to the assets of one recipe, e.g. Recipe("workflows/01-prompt-chaining")."""

    def __init__(self, path: str) -> None:
        self.root = recipes_dir() / path
        if not self.root.is_dir():
            raise FileNotFoundError(f"Recipe folder not found: {self.root}")

    def prompt(self, name: str, **variables: Any) -> str:
        return render((self.root / "prompts" / f"{name}.md").read_text("utf-8").strip(), **variables)

    def schema(self, name: str) -> dict[str, Any]:
        return _load_json(self.root / "schemas" / f"{name}.json")

    def config(self) -> dict[str, Any]:
        return _load_json(self.root / "config.json")

    def cases(self) -> list[dict[str, Any]]:
        return _load_json(self.root / "fixtures" / "cases.json")

    def json(self, relative: str) -> Any:
        """Any other JSON asset of the recipe, e.g. an eval's golden set."""
        return _load_json(self.root / relative)


_PLACEHOLDER = re.compile(r"\{\{(\w+)\}\}")


def render(template: str, **variables: Any) -> str:
    """Replaces {{name}} placeholders. Unknown placeholders are an error, not silently kept."""

    def substitute(match: re.Match[str]) -> str:
        key = match.group(1)
        if key not in variables:
            raise KeyError(f"Missing template variable: {key}")
        return str(variables[key])

    return _PLACEHOLDER.sub(substitute, template)


def today_text(value: date | None = None) -> str:
    """Formats a date like 'Monday, November 30, 2026' (locale independent)."""
    d = value or date.today()
    days = ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"]
    months = [
        "January",
        "February",
        "March",
        "April",
        "May",
        "June",
        "July",
        "August",
        "September",
        "October",
        "November",
        "December",
    ]
    return f"{days[d.weekday()]}, {months[d.month - 1]} {d.day}, {d.year}"


@cache
def _read(path: Path) -> str:
    return path.read_text("utf-8")


def _load_json(path: Path) -> Any:
    return json.loads(_read(path))
