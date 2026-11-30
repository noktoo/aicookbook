"""Registry: recipe id -> run(llm, input)."""

from cookbook.workflows import orchestrator_workers, parallelization, prompt_chaining, routing

WORKFLOWS = {
    "01-prompt-chaining": prompt_chaining.run,
    "02-routing": routing.run,
    "03-parallelization": parallelization.run,
    "04-orchestrator-workers": orchestrator_workers.run,
}
