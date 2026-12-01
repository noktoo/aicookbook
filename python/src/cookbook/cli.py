"""Run a recipe against a real provider.

    uv run cookbook 01-prompt-chaining                        # uses the first fixture input
    uv run cookbook 02-routing '{"user_input": "Move my 1:1 to Friday"}'
    uv run cookbook eval-routing-accuracy                     # runs the golden set
    LLM_PROVIDER=openai uv run cookbook 03-parallelization
"""

from __future__ import annotations

import json
import logging
import sys

from cookbook.assets import Recipe
from cookbook.llm import create_client
from cookbook.telemetry import UsageMeter, add_listener
from cookbook.workflows import WORKFLOWS, recipe_path


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    if len(sys.argv) < 2 or sys.argv[1] not in WORKFLOWS:
        sys.exit(f"usage: cookbook <{'|'.join(WORKFLOWS)}> [input-json]")
    recipe_id = sys.argv[1]
    if len(sys.argv) > 2:
        input = json.loads(sys.argv[2])
    elif recipe_id.startswith("eval-"):
        input = {}  # evals default to their golden set
    else:
        input = dict(Recipe(recipe_path(recipe_id)).cases()[0]["input"])
        input.pop("today", None)  # live runs use the real date
    meter = UsageMeter()
    add_listener(meter)
    result = WORKFLOWS[recipe_id](create_client(), input)
    print(json.dumps(result, indent=2, ensure_ascii=False))
    # Usage and estimated cost on stderr, so stdout stays pure JSON
    print(json.dumps({"usage": meter.summary()}, indent=2), file=sys.stderr)


if __name__ == "__main__":
    main()
