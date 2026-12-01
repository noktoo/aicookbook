# Agents: five levels of complexity

Ported from [agents/agent-complexity](https://github.com/daveebbelaar/ai-cookbook/tree/main/agents/agent-complexity). The original walks through five levels with the Claude Agent SDK. Levels 1–3 already exist in this cookbook as provider-neutral recipes; levels 4 and 5 are here.

| Level | Pattern | Recipe |
|---|---|---|
| 1 | Augmented LLM: one call with the right context and structured output | [bb-01 Intelligence](../building-blocks/01-intelligence), [bb-04 Validation](../building-blocks/04-validation) |
| 2 | Prompt chains and routing: fixed paths, code decides | [01 Prompt chaining](../workflows/01-prompt-chaining), [02 Routing](../workflows/02-routing) |
| 3 | Tool-calling agent: scoped autonomy over a few tools | [bb-03 Tools](../building-blocks/03-tools), [Agentic RAG](../knowledge/agentic-rag) |
| 4 | **Agent harness**: a runtime with files and APIs, policy hooks, budgets, validated output | [harness](harness) |
| 5 | **Multi-agent orchestration**: an orchestrator delegates to specialists with isolated contexts | [multi-agent](multi-agent) |

| | Augmented LLM | Tool-calling agent | Agent harness | Multi-agent |
|---|---|---|---|---|
| Cost and latency | lowest, one call | a few calls | many calls | many calls per agent |
| Predictability | high | high | medium | lower |
| Use when | the answer is in the context | a few specific tools are enough | the task needs exploration across sources | parts need separate expertise or context |

**Use the simplest level that does the job.** Every level up adds cost, latency and failure modes; the [evals](../evals) tell you whether it pays off.

## Shared assets

- `knowledge/`: a customer profile, three policies and a response template (fictional, from the original; see [NOTICE.md](NOTICE.md)). Read with the [agentic-rag](../knowledge/agentic-rag) file tools (`list_files`, `grep`, `read_file`, same limits and sandbox).
- `billing.json`: the fake payment gateway's transactions.
- `tools.json`: `check_payment_gateway(customer_id, transaction_date)` and `issue_refund(customer_id, transaction_id, amount, reason)`.

## Runtime (both recipes)

**Tool budget.** One counter per case, shared by every agent. Past `max_tool_calls`, every tool returns `{ "error": "tool call budget of {n} exhausted; finish now" }` (decision `blocked`); the finish tool still works.

**Allowlist.** A call to a tool that was not given to this agent returns `{ "error": "tool {name} is not available to this agent" }` (`blocked`). Tool definitions tell the model what exists; only code stops a call.

**Result size.** A result whose serialized JSON is longer than `max_tool_result_chars` is replaced by `{ "error": "result too large ({n} characters); narrow the request" }` (`blocked`).

**`check_payment_gateway`**: the transactions of that customer on that date, each `{ transaction_id, amount, status, duplicate_of, refund_eligible (= duplicate_of is not null), payment_method }`, as `{ "transactions": [...] }`; none → `{ "error": "no transactions for {customer_id} on {date}" }`. Returned transactions count as **verified** for this case.

**`issue_refund`** (a pre-tool hook enforces the policy; checks in this order, all `blocked` with an error):
1. not verified → `verify transaction {id} with check_payment_gateway first`
2. other customer → `transaction {id} does not belong to {customer_id}`
3. not a duplicate → `transaction {id} is not refund-eligible (not a duplicate)`
4. already refunded or pending → `transaction {id} was already refunded or is pending approval`
5. `|amount - transaction amount| > 0.005` → `amount must equal the transaction amount ({amount with 2 decimals})`
6. amount > `auto_refund_limit` → not executed: `{ "status": "pending_approval", "transaction_id", "reason": "refunds over ${limit} need L2 approval" }`, decision `pending_approval`, added to `pending_approvals` as `{ transaction_id, amount, reason }`
7. otherwise executed: `{ "refund_id": "ref_001" (counter per case, 3 digits), "transaction_id", "amount", "status": "processed", "eta": "3-5 business days" }`, added to `refunds` as `{ refund_id, transaction_id, amount }`

**Loop.** `chat` with the agent's tools, at most `max_steps` times. Each call is checked against the allowlist, then either the finish tool or the runtime executes it; every call is logged as `{ name, arguments, result, decision }` and its result goes back as a `tool` message. With a finish tool (`submit_report`): the report is validated (a non-null `refund_id` must be one issued in this case, else `{ "error": "refund_id {id} was not issued in this case" }`), the first accepted report ends the loop after the turn (`finished`), and a prose turn gets the reminder prompt. Without a finish tool (subagents), a turn without tool calls is the answer (`answered`). After `max_steps`: `max_steps_reached`, no final.
