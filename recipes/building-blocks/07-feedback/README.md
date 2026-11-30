# 07 · Feedback

Some outputs must not leave the system without a human looking at them: customer emails, payments, anything irreversible. Approval is **asynchronous** in real systems: the block returns `pending_approval` and is resumed with the reviewer's decision.

```mermaid
graph LR
    R[Request] --> G[LLM: draft]
    G --> H{Human decision}
    H -->|none yet| P[pending_approval]
    H -->|approved| A[approved]
    H -->|rejected + comment, revisions left| V[LLM: revise] --> H
    H -->|rejected, no revisions left| X[rejected]
```

| Step | What |
|------|------|
| 1 | Draft: `chat(prompts/system.md, [user: input.request])` |
| 2 | Take the next entry of `input.decisions`. If there is none → `pending_approval` |
| 3 | `approved` → done. Rejected and `revisions < max_revisions` → revise: `chat(system, [user: request, assistant: draft, user: prompts/revise.user.md(comment)])` and go to 2. Otherwise → `rejected` |

Input `{ "request": "string", "decisions": [{ "approved": true, "comment": "string" }] }` (`decisions` optional, in order)
→ result `{ "status": "approved | rejected | pending_approval", "draft": "string", "revisions": 0, "reviews": [{ "approved", "comment" }] }`.

## Production notes

- Persist the pending draft with an ID and resume when the decision arrives (queue, ticket, chat button). Don't block a thread waiting for a human.
- Record who approved what and when. That is your audit trail.
- Show the reviewer the **inputs** too (customer data, order), not just the generated text.
- Measure the approval rate. If almost everything is approved unchanged, consider sampling instead of approving everything.
