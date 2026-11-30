# 04 · Orchestrator–workers

An orchestrator LLM **plans the subtasks at runtime**, workers carry them out, and a reviewer pulls the results together. Unlike prompt chaining, the number and kind of steps are not fixed in advance.

Example: write a blog post.

```mermaid
graph LR
    A[Topic] --> B[Orchestrator: plan]
    B --> C[Worker: section 1]
    C --> D[Worker: section 2]
    D --> E[Worker: section n]
    E --> F[Reviewer]
    F --> G[Final post]
```

## Steps

System prompt for every call: `prompts/system.md`.

| # | User message (template) | Output schema |
|---|-------------------------|---------------|
| 1 | `prompts/orchestrator.user.md` (`topic`, `target_length`, `style`) | `schemas/orchestrator_plan.json` |
| 2..n | `prompts/worker.user.md`, once per planned section, **in order** | `schemas/section_content.json` |
| n+1 | `prompts/reviewer.user.md` (`topic`, `audience`, `sections`) | `schemas/review_feedback.json` |

`previous_sections` and `sections` are formatted as `=== {section_type} ===\n{content}`, with entries joined by a blank line. If no section has been written yet, `previous_sections` is `This is the first section.`

Workers run one after another on purpose: each section sees the ones before it. If the sections were independent, the workers could run in parallel (see 03).

## Input

```json
{ "topic": "string", "target_length": 1000, "style": "informative" }
```

## Result

```json
{
  "plan": { "...": "orchestrator_plan" },
  "sections": [ { "section_type": "string", "content": { "...": "section_content" } } ],
  "review": { "...": "review_feedback" }
}
```

## Changes from the original

- The original worker prompt never used `target_length` or `previous_sections`, even though the code passed them in. Both are now in the template.
- Sections are a list rather than a dict, so two sections of the same type don't overwrite each other.
- No state carries over between runs: each run starts with an empty section list. In the original, the orchestrator object kept sections from earlier runs.

## Production notes

- **Bound the plan.** Cap the number of sections and total target length in code. An orchestrator can plan more work than you want to pay for (OWASP "unbounded consumption").
- **Budget tokens per worker** (`max_tokens`) according to each section's target length, and treat `max_tokens` stop reasons as errors.
- **Parallelize independent workers.** Here the workers run in sequence because each one sees the previous sections. If yours are independent, use recipe 03's approach.
- **Context grows with every worker.** Pass summaries or key points instead of full previous sections when posts get long, and use prompt caching for the stable prefix.
- **Review is not verification.** The reviewer improves style and flow, not facts. Add fact checks or human review for published content.

## See also (official implementations)

- Python, Anthropic: [orchestrator_workers.ipynb](https://github.com/anthropics/claude-cookbooks/blob/main/patterns/agents/orchestrator_workers.ipynb)
- Java, Spring AI: [agentic-patterns/orchestrator-workers](https://github.com/spring-projects/spring-ai-examples/tree/main/agentic-patterns/orchestrator-workers)
- TypeScript, AI SDK: [Workflow patterns](https://ai-sdk.dev/docs/agents/workflows) · Cloudflare: [Agentic patterns](https://developers.cloudflare.com/agents/concepts/agentic-patterns/)
- C#: [Microsoft Agent Framework workflows](https://learn.microsoft.com/agent-framework/)

More in [docs/official-cookbooks.md](../../../docs/official-cookbooks.md).
