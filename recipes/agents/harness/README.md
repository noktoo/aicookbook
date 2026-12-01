# Agent harness (level 4)

One agent with a **runtime** instead of a hand-picked tool or two: it can explore a knowledge base and call an external API, and the harness around it decides what is allowed. This is the shape of coding agents (Claude Code, Codex, Cursor) applied to a support case.

```mermaid
graph TB
    T[Task] --> A[Agent loop, max_steps]
    A -->|list_files, grep, read_file| K[knowledge/]
    A -->|check_payment_gateway| B[Billing API]
    A -->|issue_refund| H{Policy hook}
    H -->|verified, eligible, under limit| B
    H -->|over limit| P[Pending approval]
    H -->|otherwise| X[Blocked: error to the model]
    A -->|submit_report| V{refund_id issued?}
    V -->|no| A
    V -->|yes| R[Report + trace]
```

The original runs this with the Claude Agent SDK (built-in Read/Grep, MCP tools, `max_turns`, `max_budget_usd`, JSON schema output). Here the same harness duties are plain code around the neutral `chat` loop, so it works with every provider: the rules live in the [runtime](../README.md#runtime-both-recipes), not in the prompt.

Assets: `config.json` (`max_steps` 12, `max_tool_calls` 20, `max_tool_result_chars` 4000, `auto_refund_limit` 100, `file_tools`), `prompts/system.md`, `prompts/reminder.md`, `tools.json` (`submit_report`), `fixtures/cases.json`.

Tools: `list_files`, `grep`, `read_file`, `check_payment_gateway`, `issue_refund`, `submit_report { action_taken, refund_amount, refund_id | null, policy_compliant, customer_email { subject, body } }`.

Input `{ "task": "string" }` → result
`{ "status": "finished | max_steps_reached", "report": {...} | null, "steps", "refunds": [...], "pending_approvals": [...], "tool_calls": [{ "name", "arguments", "result", "decision": "executed | blocked | pending_approval" }] }`

## Production notes

- **Put rules where the model can't talk its way past them.** "Verify before refunding", the refund limit and idempotency are hooks in code. The prompt explains them; the hook enforces them.
- **Side effects need a human or a hard limit.** Above the limit, the action becomes a pending approval (see [bb-07 Feedback](../../building-blocks/07-feedback) for the approval flow). Make side-effecting tools idempotent.
- **Budgets on everything**: turns, tool calls, result size, and in production tokens and money (the original caps at $1 per run).
- **Validate the final claim against the trace.** A report that names a refund id that was never issued is rejected, so downstream systems can trust it.
- **Keep the trace.** Every call with arguments, result and decision is the audit log; in regulated environments it is the evidence.
- **Sandbox the runtime.** Read-only mounts for knowledge, no shell unless you need it, and if you do: containers, no network, least-privilege credentials.
