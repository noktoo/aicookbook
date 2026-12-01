# Multi-agent orchestration (level 5)

An **orchestrator** splits the case into jobs and delegates them to **specialist agents**, each with its own prompt, its own tools and its own context. A subagent sees only the task it is given and returns only its final answer; the orchestrator never sees its internal steps. That keeps each context small and focused, at the price of more calls and a harder-to-follow flow.

```mermaid
graph TB
    T[Case] --> O[Orchestrator: delegate, issue_refund, submit_report]
    O -->|task| R[Researcher: files + check_payment_gateway]
    O -->|task| D[Drafter: files]
    O -->|task| C[Compliance reviewer: files]
    R -->|answer| O
    D -->|answer| O
    C -->|answer| O
    O --> Rep[Report + delegations trace]
```

The original uses Claude Agent SDK subagents (`AgentDefinition` per role, the `Task` tool). Here a subagent is the same bounded loop as the [harness](../harness) with a different prompt and tool list, called through a `delegate` tool. All agents of a case share one [runtime](../README.md#runtime-both-recipes): one tool budget, one set of verified transactions, one refund ledger.

Assets: `config.json` (`max_steps` 10, `subagent_max_steps` 8, `max_tool_calls` 40 for the whole case, `orchestrator_tools`, `agents` with `description` and `tools` per role), `prompts/orchestrator.md`, `prompts/researcher.md`, `prompts/drafter.md`, `prompts/compliance_reviewer.md`, `prompts/reminder.md`, `tools.json` (`delegate`, `submit_report`), `fixtures/cases.json`.

**`delegate { agent, task }`**: unknown agent → `blocked` error. Otherwise run the loop with `prompts/{agent}.md` as system prompt, `task` as the only user message, the agent's tools, `subagent_max_steps`, no finish tool. Tool result: `{ "agent", "status", "answer" }`. Each delegation is recorded as `{ agent, task, status, answer, steps, tool_calls }`.

Only the orchestrator may call `issue_refund`; the allowlist enforces that a subagent can't, even if it tries.

`submit_report { research_summary, duplicate_confirmed, refund_amount, refund_id | null, compliance_approved, final_action, customer_email { subject, body } }`, validated like the harness report.

Input `{ "task": "string" }` → result
`{ "status", "report", "steps", "delegations": [...], "refunds", "pending_approvals", "tool_calls" }` (the orchestrator's own calls).

## Production notes

- **Start with one agent.** Multi-agent setups cost several times more tokens and are harder to debug. Split only when one context can't hold the work, or roles need different tools, permissions or models.
- **Write delegation tasks like tickets.** The subagent knows nothing else: include the facts, the expected output format and the boundaries.
- **Different models per role** are a common optimisation (a small model for drafting, a strong one for the orchestrator). The cookbook passes one client; add a factory per role if you need it.
- **Least privilege per agent**, enforced in code. The agent that writes to customers should not be the one that moves money.
- **Trace across agents.** Keep the delegation tree (task, answer, steps, tool calls) and correlate it with one case id; this is what you will debug from.
- **Parallelise independent subtasks** with care: the shared budget and ledger then need proper locking.
