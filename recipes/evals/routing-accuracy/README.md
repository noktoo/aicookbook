# Eval · Routing accuracy

Measures how well the **router** of [02 · Routing](../../workflows/02-routing) classifies requests. It runs the router's prompt and schema against a versioned golden set and scores the results in plain code. Use it before and after changing the router prompt or model ([ADR 0007](../../../docs/adr/0007-evals-as-recipes.md)).

```mermaid
graph LR
    G[golden-set.json] --> L{for each case}
    L --> R[LLM: router prompt + schema]
    R --> C[compare predicted vs expected]
    C --> S[accuracy, precision/recall per label, failures]
    S --> P{accuracy >= min_accuracy?}
```

## Steps

| # | What | Details |
|---|------|---------|
| 1 | Load cases | `input.cases` if given, otherwise `golden-set.json` |
| 2 | Classify each case **sequentially** | System prompt `route.system`, schema `calendar_request_type`, both from `config.target_recipe` |
| 3 | Score in code | predicted = `request_type` (confidence is reported, not used for scoring) |

Scoring, identical in every language:

- `accuracy = correct / total`
- per label from `config.labels`: `precision = tp / (tp + fp)`, `recall = tp / support`. Both are `null` when the denominator is 0. `support` = number of cases with that expected label
- `passed = accuracy >= config.min_accuracy`
- `failures` lists every wrong case in golden-set order

The cases run sequentially so that the mock replays deterministically. Against a real provider you would run them with bounded concurrency.

## Input

```json
{ "cases": [ { "id": "string", "input": { "user_input": "string" }, "expected": "new_event | modify_event | other" } ], "batch": false }
```

`cases` is optional. Without it, the golden set is used. `"batch": true` sends all cases through the provider's batch API (`completeJsonBatch`, porting guide §2) instead of one call after the other: about half the price, results within 24 hours, so it suits large golden sets and nightly runs rather than an interactive check. A case whose batch request failed counts as wrong with `predicted = "error:<code>"`.

## Result

```json
{
  "total": 12, "correct": 11, "accuracy": 0.9167, "min_accuracy": 0.9, "passed": true,
  "per_label": { "new_event": { "precision": 1.0, "recall": 1.0, "support": 4 } },
  "failures": [ { "id": "string", "expected": "string", "predicted": "string", "confidence": 0.6 } ]
}
```

## Running

```bash
cd python && uv run cookbook eval-routing-accuracy                  # Anthropic (default)
LLM_PROVIDER=openai LLM_MODEL=gpt-5.4-mini uv run cookbook eval-routing-accuracy
```

Compare two models or prompt versions by running the eval for each and diffing `accuracy` and `failures`.

## Maintaining the golden set

- Add every production misroute you find as a new case. The set should grow with real traffic.
- Keep it balanced across labels, and keep the adversarial cases (prompt injection, other languages, ambiguous phrasing).
- Never copy golden-set cases into the prompt as examples, or the eval measures memorisation instead of generalisation.
- The fixture tests in `fixtures/cases.json` only check the **scoring code**, with a mocked model.
