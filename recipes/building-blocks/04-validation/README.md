# 04 · Validation

Structured output guarantees the **shape** of the JSON, not that the values make sense. Validate the semantics in code and give the model one chance to repair its answer.

```mermaid
graph LR
    I[Input] --> L[LLM: structured output]
    L --> V{Code validation}
    V -->|valid| D[Result]
    V -->|invalid, attempts left| R[Retry with error list] --> L
    V -->|invalid, no attempts left| F[invalid]
```

| Step | What |
|------|------|
| 1 | `completeJson(prompts/system.md, input.input, task_result)` |
| 2 | Validate in code, in this order: `task` non-empty (after trimming) → `task must not be empty`; `priority` within `config.min_priority..max_priority` → `priority must be between 1 and 5 (got {p})` |
| 3 | If invalid and attempts are left: call again with user message `prompts/retry.user.md` (`input`, `errors` joined by `; `) |

Input `{ "input": "string" }` → result `{ "status": "valid | invalid", "attempts": 1, "result": { "task", "completed", "priority" }, "errors": [] }` (`errors` and `result` belong to the last attempt).

## Production notes

- Range checks belong in code because the portable schema subset has no `minimum`/`maximum` ([ADR 0003](../../../docs/adr/0003-native-structured-outputs.md)).
- Keep repair attempts low (1–2). If the model keeps failing, the prompt or the schema needs work, so log it.
- Validate against **business rules** too (known customer, allowed status transition), not just types.
