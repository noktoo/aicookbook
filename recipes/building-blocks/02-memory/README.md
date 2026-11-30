# 02 · Memory

LLMs are stateless: each call only knows what you send with it. "Memory" means the **application** stores the conversation and sends the relevant part again.

```mermaid
graph LR
    S[(Conversation store)] --> H[History]
    H --> L[LLM]
    N[New message] --> L
    L --> A[Answer]
    A --> S
```

| Step | Call |
|------|------|
| 1 | `chat(system = prompts/system.md, messages = input.history + [user: input.message])` |
| 2 | Append the user message and the answer to the history and return it |

Input `{ "history": [{ "role": "user|assistant", "content": "string" }], "message": "string" }` (`history` optional)
→ result `{ "answer": "string", "history": [...] }`.

The block is **stateless itself**: the caller stores the returned history (session, database, cache) and passes it in next time.

## Production notes

- **Bound the context.** Long histories cost tokens and latency. Keep the last *n* turns, summarise older ones, or retrieve only relevant facts (RAG / long-term memory).
- **Prompt caching** makes a stable prefix (system prompt plus early history) much cheaper on repeated calls.
- History is user data. Apply the same retention, access control and deletion rules as for any other personal data.
