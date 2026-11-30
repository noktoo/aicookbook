"""Registry: recipe id -> run(llm, input)."""

from cookbook.evals import routing_accuracy
from cookbook.workflows import evaluator_optimizer, orchestrator_workers, parallelization, prompt_chaining, routing

WORKFLOWS = {
    "01-prompt-chaining": prompt_chaining.run,
    "02-routing": routing.run,
    "03-parallelization": parallelization.run,
    "04-orchestrator-workers": orchestrator_workers.run,
    "05-evaluator-optimizer": evaluator_optimizer.run,
    "eval-routing-accuracy": routing_accuracy.run,
}


def recipe_path(recipe_id: str) -> str:
    """Maps a registry id to its asset folder: eval-* -> evals/*, everything else -> workflows/*."""
    return f"evals/{recipe_id.removeprefix('eval-')}" if recipe_id.startswith("eval-") else f"workflows/{recipe_id}"
