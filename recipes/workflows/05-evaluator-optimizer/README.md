# 05 · Evaluator–optimizer

One LLM **generates**, a second **evaluates** against explicit criteria, and the feedback goes into the next attempt. The loop stops when the evaluator passes the text or when the iteration budget runs out. Cheap, deterministic checks run in code **before** the LLM evaluator.

Example: a release note for end users.

```mermaid
graph LR
    A[Task + criteria] --> G[LLM: generate]
    G --> R{Rule checks in code}
    R -->|fail| F[Feedback]
    R -->|ok| E[LLM: evaluate]
    E -->|NEEDS_IMPROVEMENT| F
    F --> G
    E -->|PASS| D[accepted]
    F -->|max_iterations reached| M[max_iterations_reached]
```

## Steps (per iteration, at most `config.max_iterations`)

| # | System prompt | User message | Output schema |
|---|---------------|--------------|---------------|
| 1 | `prompts/generator.system.md` | `prompts/generator.user.md` (`task`, `criteria`, `previous_attempts`) | `schemas/draft.json` |
| 2 | **Rule checks in code**: if `input.max_words` is set and the draft is longer, the result is `NEEDS_IMPROVEMENT` with feedback `The text has {n} words; the limit is {max_words}. Shorten it.` and issues `["At most {max_words} words"]`. The LLM evaluator is **not** called. | | |
| 3 | `prompts/evaluator.system.md` | `prompts/evaluator.user.md` (`task`, `criteria`, `draft`) | `schemas/evaluation.json` |

Formatting, identical in every language:

- `criteria`: one line per criterion, `- {criterion}`, joined by `\n`
- `previous_attempts`: `None yet.` for the first iteration, otherwise one block per attempt, `Attempt {n}:\n{content}\nFeedback: {feedback}`, joined by `\n\n`
- word count: the number of whitespace-separated tokens in `content`

## Input

```json
{ "task": "string", "criteria": ["string"], "max_words": 80 }
```

`max_words` is optional.

## Result

```json
{
  "status": "accepted | max_iterations_reached",
  "iterations": 2,
  "final": "string (last draft, also if not accepted)",
  "history": [
    { "draft": { "content": "string", "notes": "string" }, "evaluated_by": "rule | llm", "evaluation": { "status": "PASS | NEEDS_IMPROVEMENT", "feedback": "string", "issues": ["string"] } }
  ]
}
```

## When to use

- There are clear criteria a reviewer can check, and iteration measurably improves the result (writing to a style guide, translations, code that has to pass checks).
- A human would also go through draft, review and revise.

Don't use it when one good prompt already meets the criteria. Every iteration costs at least two calls.

## Production notes

- **Deterministic checks first.** Length, format, required terms, links, compiling code or tests: check everything you can in code and spend the LLM evaluator only on what needs judgement. That is cheaper, faster and not fooled by the generator.
- **Budget the loop.** `max_iterations` caps cost and latency. Log how often the budget runs out: that is a signal that the criteria or the generator prompt need work.
- **Avoid self-grading bias.** Use a separate evaluator prompt, and consider a different (or stronger) model for evaluation than for generation.
- **Return the best effort explicitly.** `max_iterations_reached` still returns the last draft. Decide per use case whether to show it, flag it for human review or fail.
- **Evaluate the evaluator.** Run it against a small golden set of good and bad texts (see [`recipes/evals`](../../evals)) before trusting its PASS.

## See also (official implementations)

- Python, Anthropic: [evaluator_optimizer.ipynb](https://github.com/anthropics/claude-cookbooks/blob/main/patterns/agents/evaluator_optimizer.ipynb)
- Java, Spring AI: [agentic-patterns/evaluator-optimizer](https://github.com/spring-projects/spring-ai-examples/tree/main/agentic-patterns/evaluator-optimizer)
- TypeScript, AI SDK: [Workflow patterns](https://ai-sdk.dev/docs/agents/workflows) · Cloudflare: [Agentic patterns](https://developers.cloudflare.com/agents/concepts/agentic-patterns/)
- C#: [Microsoft Agent Framework workflows](https://learn.microsoft.com/agent-framework/)

More in [docs/official-cookbooks.md](../../../docs/official-cookbooks.md).
