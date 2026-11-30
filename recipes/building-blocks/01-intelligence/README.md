# 01 · Intelligence

The only truly "AI" part: send text to a model, get text back. Everything else in this folder is ordinary software around that call.

```mermaid
graph LR
    A[Prompt] --> B[LLM] --> C[Answer]
```

| Step | Call |
|------|------|
| 1 | `chat(system = prompts/system.md, messages = [user: input.prompt])` |

Input `{ "prompt": "string" }` → result `{ "answer": "string" }`.

## Production notes

- A free-text answer is fine for humans. As soon as **code** consumes the output, use structured output instead (see [04 · Validation](../04-validation)).
- Set `max_tokens`, a timeout and a model per use case. Log token usage per call.
