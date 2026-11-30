# 02 · Routing

One LLM call classifies the request. Plain code then hands it to a specialised handler with its own prompt and schema.

```mermaid
graph LR
    A[User input] --> B[LLM router]
    B --> C{Route}
    C -->|new_event| D[New event handler]
    C -->|modify_event| E[Modify event handler]
    C -->|other| F[unsupported]
    C -->|confidence too low| G[low_confidence]
    D --> H[Response]
    E --> H
```

## Steps

| # | System prompt | User message | Output schema |
|---|---------------|--------------|---------------|
| 1 | `prompts/route.system.md` | `input.user_input` | `schemas/calendar_request_type.json` |
| – | **Decision**: `confidence_score < threshold` → `low_confidence`; `other` → `unsupported` | | |
| 2a | `prompts/new_event.system.md` | router `description` | `schemas/new_event_details.json` |
| 2b | `prompts/modify_event.system.md` | router `description` | `schemas/modify_event_details.json` |

The response is built **deterministically in code**, not by the LLM. The text must be identical in every language, because the tests check it:

- new: `Created new event '{name}' for {date} with {participants joined by ", "}` → link `calendar://new?event={urlencode(name)}`
- modify: `Modified event '{event_identifier}' with the requested changes` → link `calendar://modify?event={urlencode(event_identifier)}`

`urlencode` means RFC 3986 percent encoding (space → `%20`, never `+`).

## Input

```json
{ "user_input": "string", "today": "string (optional)" }
```

## Result

```json
{
  "status": "handled | low_confidence | unsupported",
  "route": { "...": "calendar_request_type" },
  "details": { "...": "new_event_details | modify_event_details" } | null,
  "response": { "success": true, "message": "string", "calendar_link": "string | null" } | null
}
```

## When to use

- Inputs fall into clearly separate categories that need different prompts, tools or models.
- A cheap, fast model can route, and stronger models handle the hard cases.

## Changes from the original

- Low confidence and unsupported requests are explicit statuses instead of `None`.
- The `modify_event` prompt now gets `today` too, so relative dates ("Wednesday") resolve correctly.
