# 03 · Parallelization (guardrails)

Independent LLM calls run **at the same time**, and plain code combines their results. Here two guardrails check the same input.

```mermaid
graph LR
    A[User input] --> B[Calendar check]
    A --> C[Security check]
    B --> D{Aggregate}
    C --> D
    D -->|valid| E[continue]
    D -->|invalid| F[reject]
```

## Steps (concurrent)

| System prompt | User message | Output schema |
|---------------|--------------|---------------|
| `prompts/calendar_validation.system.md` | `input.user_input` | `schemas/calendar_validation.json` |
| `prompts/security_check.system.md` | `input.user_input` | `schemas/security_check.json` |

**Aggregation:** `valid = is_calendar_request && confidence_score >= threshold && is_safe`

Idiomatic concurrency per language: `ThreadPoolExecutor` (Python, sync SDK clients), `Promise.all` (TypeScript), `Task.WhenAll` (C#), `CompletableFuture` on virtual threads (Java 21).

## Input

```json
{ "user_input": "string" }
```

## Result

```json
{
  "valid": true,
  "calendar": { "...": "calendar_validation" },
  "security": { "...": "security_check" }
}
```

## When to use

- Several independent checks or views of the same input (guardrails, voting, multiple reviewers).
- Latency matters: total time ≈ slowest call instead of the sum.

## Production notes

- An LLM-based injection check is **one** layer, not a security boundary. Keep least-privilege tools and output validation on top of it.
- A common variant runs the guardrails at the same time as the actual work and throws the result away if a check fails.
