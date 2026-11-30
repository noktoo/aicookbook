# 06 · Recovery

Things fail: providers are overloaded, limits hit, data is incomplete. Recovery means deciding **per error type** whether to retry, degrade or fall back. Never crash and never silently return nonsense.

```mermaid
graph LR
    C[LLM call] --> E{Error?}
    E -->|no| V{Data complete?}
    V -->|yes| OK[ok]
    V -->|no| DG[degraded]
    E -->|retryable, attempts left| B[Backoff] --> C
    E -->|permanent or no attempts left| FB[fallback]
```

| Step | What |
|------|------|
| 1 | `completeJson(prompts/system.md, input.text, user_info)` |
| 2 | On `LlmError` with `retryable = true`: wait `backoff_ms * 2^(attempt-1)`, retry up to `max_attempts` |
| 3 | On a permanent error, or when attempts are exhausted: `fallback` with `config.fallback_message` |
| 4 | Success with `age` → `ok`, message `{name} is {age} years old`. Without `age` → `degraded`, message `User {name} has email {email}` |

Input `{ "text": "string" }` → result `{ "status": "ok | degraded | fallback", "attempts": 1, "message": "string", "data": { "name", "email", "age" } | null, "errors": ["overloaded"] }`.

Mock semantics: a mock response `{ "$error": "<code>" }` raises an `LlmError` with that code. `overloaded`, `rate_limited` and `timeout` are retryable, everything else is permanent.

## Production notes

- The official SDKs already retry connection errors, 429 and 5xx (2 retries by default). Application-level retries cover what is left, so **don't multiply** retry layers into minutes of waiting.
- Add jitter to the backoff, and honour `retry-after` for rate limits.
- Distinguish **degraded** (partial answer, still useful) from **fallback** (no answer). Users and monitoring need to know the difference.
- Alert on the fallback rate, not on single errors.
