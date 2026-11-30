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

## Production notes

- **Route with a small model.** Classification rarely needs the largest model. Measure it with [`recipes/evals/routing-accuracy`](../../evals/routing-accuracy) before and after switching.
- **Tune the confidence threshold with data**, not by feel: look at the eval's failures and at the production `low_confidence` rate.
- **Plan the fallback.** `low_confidence` and `unsupported` need a user-facing answer (ask back, hand over to a human, generic handler) and should never fail silently.
- **Handlers are the trust boundary.** Each handler gets only the tools and permissions for its route (least privilege). The router decides *which* code runs, never *what it is allowed to do*.
- **Log the route decision** (type, confidence) per request. It is the most useful metric for this pattern.

## See also (official implementations)

- Python, Anthropic: [basic_workflows.ipynb](https://github.com/anthropics/claude-cookbooks/blob/main/patterns/agents/basic_workflows.ipynb)
- Java, Spring AI: [agentic-patterns/routing-workflow](https://github.com/spring-projects/spring-ai-examples/tree/main/agentic-patterns/routing-workflow)
- TypeScript, AI SDK: [Workflow patterns](https://ai-sdk.dev/docs/agents/workflows) · Cloudflare: [Agentic patterns](https://developers.cloudflare.com/agents/concepts/agentic-patterns/)
- C#: [Microsoft Agent Framework workflows](https://learn.microsoft.com/agent-framework/)

More in [docs/official-cookbooks.md](../../../docs/official-cookbooks.md).
