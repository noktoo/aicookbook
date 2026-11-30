# 01 · Prompt chaining

Split a task into a fixed sequence of LLM calls. Each step gets the previous step's output, and a **gate** (plain code, no LLM) can stop the chain early.

Example: a calendar assistant turns free text into a confirmed event.

```mermaid
graph LR
    A[User input] --> B[LLM 1: extract]
    B --> C{Gate}
    C -->|pass| D[LLM 2: parse details]
    C -->|fail| E[rejected]
    D --> F[LLM 3: confirmation]
    F --> G[accepted]
```

## Steps

| # | System prompt | User message | Output schema |
|---|---------------|--------------|---------------|
| 1 | `prompts/extract.system.md` | `input.user_input` | `schemas/event_extraction.json` |
| – | **Gate**: continue only if `is_calendar_event` and `confidence_score >= config.confidence_threshold` | | |
| 2 | `prompts/parse.system.md` | step 1 `description` | `schemas/event_details.json` |
| 3 | `prompts/confirm.system.md` | step 2 result serialized as JSON | `schemas/event_confirmation.json` |

Template variables: `today` (e.g. `Monday, November 30, 2026`, English, from `input.today` or the current date) and `assistant_name` (from `config.json`).

## Input

```json
{ "user_input": "string", "today": "string (optional)" }
```

## Result

```json
{
  "status": "accepted | rejected",
  "extraction": { "...": "event_extraction" },
  "details": { "...": "event_details" } | null,
  "confirmation": { "...": "event_confirmation" } | null
}
```

## When to use

- The task breaks down cleanly into steps that always run in the same order.
- You want cheap early exits (gate) before the expensive steps.
- Each step can be tested and tuned on its own.

## Changes from the original

- The gate threshold sits in `config.json` and uses `>=`, the same as all other recipes.
- The result always contains `extraction`, so you can see why the chain stopped.
