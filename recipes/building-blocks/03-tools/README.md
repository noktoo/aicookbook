# 03 · Tools

The model cannot act on its own. It **requests** a function call with JSON arguments, your code executes it, and the result goes back to the model. That repeats until the model answers in text or the step budget runs out.

```mermaid
graph LR
    Q[Question] --> L[LLM with tool definitions]
    L -->|tool call| X[Your code executes the tool]
    X -->|result| L
    L -->|text| A[Answer]
```

Assets: `tools.json` (provider-neutral definitions: `name`, `description`, `input_schema`), `data/orders.json` (the "database"), `config.json` (`max_steps`).

| Step | What |
|------|------|
| 1 | `chat(system, messages, tools)` |
| 2 | If the turn has tool calls: append an assistant message with the calls, execute each one **in code**, append one `tool` message per result (JSON), go to 1 |
| 3 | Otherwise: the turn's text is the answer |

Tool `get_order_status(order_id)` returns the order record, or `{ "error": "order not found: {order_id}" }`. Unknown tool names return `{ "error": "unknown tool: {name}" }`. **Errors are tool results, not exceptions**, so the model can react to them.

Input `{ "question": "string" }` → result
`{ "status": "answered | max_steps_reached", "answer": "string | null", "steps": 2, "tool_calls": [{ "name", "arguments", "result" }] }`
(`steps` = number of `chat` calls.)

## Production notes

- **Least privilege.** Expose only the tools a use case needs, with the narrowest scope (read-only where possible, the current user's data only). The model is not a security boundary.
- **Validate arguments in code** before executing. Strict schemas help, but IDs, ranges and permissions are your job.
- **Human approval for side effects** (refunds, emails, deletions). See [07 · Feedback](../07-feedback).
- **Bound the loop** (`max_steps`) and log every call with arguments and duration.
- Tool results enter the prompt. Treat data from external systems as untrusted (indirect prompt injection).
