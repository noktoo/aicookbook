"""Eval · Routing accuracy: score the 02-routing router against a golden set. Spec: recipes/evals/routing-accuracy."""

from __future__ import annotations

import logging
from typing import Any

from cookbook.assets import Recipe
from cookbook.llm import LlmClient

logger = logging.getLogger(__name__)
recipe = Recipe("evals/routing-accuracy")


def _ratio(numerator: int, denominator: int) -> float | None:
    return numerator / denominator if denominator else None


def run(llm: LlmClient, input: dict[str, Any]) -> dict[str, Any]:
    config = recipe.config()
    target = Recipe(config["target_recipe"])
    system = target.prompt(config["target_prompt"])
    schema = target.schema(config["target_schema"])
    cases = input.get("cases") or recipe.json("golden-set.json")

    results = []
    if input.get("batch"):
        # Batch API: about half the price, results within 24 h; for large golden sets and nightly runs
        requests = [
            {
                "id": c["id"],
                "system": system,
                "user": c["input"]["user_input"],
                "schema_name": config["target_schema"],
                "schema": schema,
            }
            for c in cases
        ]
        for case, item in zip(cases, llm.complete_json_batch(requests), strict=True):
            route = item["value"] or {"request_type": f"error:{item['error']}", "confidence_score": 0.0}
            results.append((case, route["request_type"], route["confidence_score"]))
    else:
        # Sequential on purpose: deterministic order for the mock, gentle on rate limits
        for case in cases:
            route = llm.complete_json(system, case["input"]["user_input"], config["target_schema"], schema)
            results.append((case, route["request_type"], route["confidence_score"]))

    correct = sum(1 for case, predicted, _ in results if predicted == case["expected"])
    per_label = {}
    for label in config["labels"]:
        tp = sum(1 for case, predicted, _ in results if predicted == label and case["expected"] == label)
        predicted_count = sum(1 for _, predicted, _ in results if predicted == label)
        support = sum(1 for case, _, _ in results if case["expected"] == label)
        per_label[label] = {"precision": _ratio(tp, predicted_count), "recall": _ratio(tp, support), "support": support}

    accuracy = correct / len(results) if results else 0.0
    failures = [
        {"id": case["id"], "expected": case["expected"], "predicted": predicted, "confidence": confidence}
        for case, predicted, confidence in results
        if predicted != case["expected"]
    ]
    logger.info("routing accuracy %.3f (%d/%d)", accuracy, correct, len(results))
    return {
        "total": len(results),
        "correct": correct,
        "accuracy": accuracy,
        "min_accuracy": config["min_accuracy"],
        "passed": accuracy >= config["min_accuracy"],
        "per_label": per_label,
        "failures": failures,
    }
