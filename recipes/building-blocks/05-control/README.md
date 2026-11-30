# 05 · Control

Let the LLM do what it is good at (understanding the input) and let **code** decide what happens next. That keeps the flow predictable, testable and cheap.

```mermaid
graph LR
    I[Input] --> C[LLM: classify intent]
    C --> D{Code}
    D -->|question| Q[LLM answers]
    D -->|request| R[Code: process]
    D -->|complaint| K[Code: escalate]
```

| Step | What |
|------|------|
| 1 | `completeJson(prompts/classify.system.md, input.input, intent_classification)` |
| 2 | `question` → `chat(prompts/answer.system.md, [user: input.input])`, `handled_by = llm` |
| 2 | `request` → `Processing your request: {input}`, `handled_by = code` |
| 2 | `complaint` → `I understand your concern about: {input}. Let me escalate this.`, `handled_by = code` |

Input `{ "input": "string" }` → result `{ "intent", "confidence", "handled_by": "llm | code", "response" }`.

This block is the minimal form of [02 · Routing](../../workflows/02-routing), which adds confidence thresholds and specialised extraction per route.

## Production notes

- Handle the "none of the above" case explicitly. A forced choice between three labels will misclassify everything else.
- Every branch that code can handle without an LLM saves cost and is easier to test.
