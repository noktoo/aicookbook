# 0013: Agent harness and subagents as plain code around the neutral loop, policies as hooks

- Status: Accepted
- Date: 2026-12-01

## Context

Levels 4 and 5 of the original (`agents/agent-complexity`) use the Claude Agent SDK: built-in file tools, MCP tools, `max_turns`, `max_budget_usd`, JSON-schema output and subagents via `AgentDefinition` and the `Task` tool. That SDK is Claude-only and Python/TypeScript-only. The cookbook needs the same ideas with every provider and in four languages.

## Decision

- Build the harness as **plain code around the neutral `chat` loop** (ADR 0008): one bounded loop function per language, reused for the harness, the orchestrator and every subagent.
- Enforce rules as **hooks in code**: a tool allowlist per agent, a shared tool-call budget per case, a result-size cap, and the refund policy (verify first, eligibility, idempotency, exact amount, approval above a limit). The prompt explains the rules; the code enforces them.
- Get the final answer through a **finish tool** (`submit_report`) and validate it against the trace (a reported refund id must have been issued), the same pattern as agentic RAG (ADR 0010).
- Subagents are the same loop with their own prompt, tool list and a fresh message list, called through a `delegate` tool; they share the case's runtime (budget, verified transactions, ledger).
- Reuse the agentic-rag file tools for the knowledge base instead of a shell.

## Alternatives considered

- **Claude Agent SDK / OpenAI Agents SDK**: the shortest path in one language and with one provider, and the right choice when you are committed to one. They would hide the harness mechanics this cookbook wants to show and break provider neutrality.
- **A general shell tool** (as coding agents have): far more capability, but it needs real sandboxing (containers, no network) to be safe. Out of scope; documented in the production notes.
- **Frameworks (LangGraph, Semantic Kernel agents, Spring AI, Koog)**: ruled out by ADR 0002; linked from the official cookbooks page.

## Consequences

- The policy logic is testable without a model: fixtures drive blocked, pending and executed refunds deterministically.
- No token or money budget yet: `Turn` carries no usage. Observability (usage and cost per call) is the planned follow-up.
- Subagents run sequentially; parallel delegation would need locking around the shared runtime.
