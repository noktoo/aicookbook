"""Small, deterministic text helpers shared by retrieval and the hash embedder (same rules in every language)."""

from __future__ import annotations

import math
import re

_NON_ALNUM = re.compile(r"[^a-z0-9]+")


def tokenize(text: str) -> list[str]:
    """Lowercase, split on anything that is not an ASCII letter or digit, drop empty pieces."""
    return [t for t in _NON_ALNUM.split(text.lower()) if t]


def fnv1a32(text: str) -> int:
    h = 0x811C9DC5
    for byte in text.encode("utf-8"):
        h ^= byte
        h = (h * 0x01000193) & 0xFFFFFFFF
    return h


def round4(value: float) -> float:
    """Half-up rounding to 4 decimals, identical in all languages (Python's round() is half-even)."""
    return math.floor(value * 10000 + 0.5) / 10000
