// Building block 07 · Feedback: human approval, asynchronous. Spec: recipes/building-blocks/07-feedback
import { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";

const recipe = new Recipe("building-blocks/07-feedback");

export interface Decision {
  approved: boolean;
  comment?: string;
}
export interface FeedbackInput {
  request: string;
  decisions?: Decision[];
}
export interface FeedbackResult {
  status: "approved" | "rejected" | "pending_approval";
  draft: string;
  revisions: number;
  reviews: { approved: boolean; comment: string }[];
}

export async function run(llm: LlmClient, input: FeedbackInput): Promise<FeedbackResult> {
  const system = recipe.prompt("system");
  const decisions = input.decisions ?? [];
  const maxRevisions = recipe.config<{ max_revisions: number }>().max_revisions;
  let draft = (await llm.chat(system, [{ role: "user", content: input.request }])).text ?? "";
  let revisions = 0;
  const reviews: FeedbackResult["reviews"] = [];

  for (;;) {
    const decision = decisions[reviews.length];
    // No decision yet: hand back and resume later, never block waiting for a human
    if (!decision) return { status: "pending_approval", draft, revisions, reviews };
    reviews.push({ approved: decision.approved, comment: decision.comment ?? "" });
    if (decision.approved) return { status: "approved", draft, revisions, reviews };
    if (revisions === maxRevisions) return { status: "rejected", draft, revisions, reviews };

    draft =
      (
        await llm.chat(system, [
          { role: "user", content: input.request },
          { role: "assistant", content: draft },
          { role: "user", content: recipe.prompt("revise.user", { comment: decision.comment ?? "" }) },
        ])
      ).text ?? "";
    revisions++;
  }
}
