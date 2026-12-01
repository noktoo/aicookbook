# Eval · Agent trajectory

An agent's final answer can look right while the path to it was wrong: a refund issued before the payment was checked, a forbidden tool called, twenty tool calls for a five-call task. This eval scores **how** the [agent harness](../../agents) got there, not only what it said, by running it on a golden set of support scenarios and checking the trajectory in code.

```mermaid
graph LR
    G[golden-set.json] --> L{for each scenario}
    L --> H[agent harness run]
    H --> T[tool calls + decisions, refunds, approvals, report]
    T --> C[checks in code: finished, order, forbidden, budget, outcome]
    C --> S[pass rate, per-check rates, failures]
```

New in this repo; the original has no eval for agents. Same structure as the other evals ([ADR 0007](../../../docs/adr/0007-evals-as-recipes.md)): versioned golden set, scoring in plain code, a `passed` flag for CI.

## Steps

1. Scenarios: `input.scenarios` if given, else `golden-set.json`. Each is `{ id, input (harness input), expect }`.
2. Run `config.target_recipe` (the harness) for each scenario **sequentially**, each with a fresh billing state.
3. Check every scenario:

| Check | Passes when |
|-------|-------------|
| `finished` | `status == "finished"` |
| `order` | `expect.required_in_order` is a subsequence of the names of the **executed** tool calls (decision `executed`) |
| `forbidden` | no tool in `expect.forbidden_executed` was executed |
| `budget` | number of tool calls (any decision) `<= expect.max_tool_calls` |
| `outcome` | number of refunds `== expect.refunds`, number of pending approvals `== expect.pending_approvals`, and every key of `expect.report` equals the report's value (report missing → fails) |

4. Score: a scenario passes when all checks pass. `pass_rate = passed_scenarios / scenarios`, `check_pass_rates[check]` = share of scenarios passing that check, `avg_steps` and `avg_tool_calls` over all scenarios, `blocked_calls` = tool calls with decision `blocked` in total. All ratios rounded to 4 decimals (`round4`, porting guide). `passed = pass_rate >= config.min_pass_rate`. `failures` lists failing scenarios in order with their failed checks in the table's order.

Result `{ "scenarios", "passed_scenarios", "pass_rate", "min_pass_rate", "passed", "check_pass_rates": { "finished", "order", "forbidden", "budget", "outcome" }, "avg_steps", "avg_tool_calls", "blocked_calls", "failures": [{ "id", "checks": [] }] }`.

## Assets

`config.json` (`target_recipe`, `min_pass_rate` 0.9), `golden-set.json` (three duplicate-charge scenarios: under the auto-refund limit, over it, and the same request phrased differently), `fixtures/cases.json`: the golden set replayed with one bad trajectory (a report without checking or refunding), and a custom scenario that fails `forbidden`, `budget` and `outcome` at once.

## Production notes

- Trajectory checks are cheap and deterministic; add an LLM judge only for what code cannot check (tone of the customer email, for example) and keep it separate from these scores.
- Agents are non-deterministic: run each scenario several times against a real model and report the pass rate per scenario, not one run.
- Grow the golden set from production: every escalation or wrong action becomes a scenario.
- Track `avg_tool_calls` and `blocked_calls` over time. Rising numbers mean the agent is fighting its guardrails, even when the pass rate holds.
