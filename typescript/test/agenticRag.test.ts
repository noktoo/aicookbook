// The agentic-rag tools against the shared tool fixtures, plus the reminder flow.
import { describe, expect, it } from "vitest";
import { Recipe, type Json } from "../src/assets.js";
import { tools, run } from "../src/knowledge/agenticRag.js";
import { MockClient } from "../src/llm.js";

const recipe = new Recipe("knowledge/agentic-rag");
const toolCases = recipe.json<{ id: string; tool: string; arguments: Json; expect: Json }[]>("fixtures/tools.json");

describe("agentic-rag tools", () => {
  for (const c of toolCases) {
    it(c.id, () => expect(tools().execute(c.tool, c.arguments)).toEqual(c.expect));
  }

  it("sends the reminder after a prose answer", async () => {
    const fixture = recipe.cases().find((c) => c.id === "prose-answer-gets-one-reminder")!;
    const llm = new MockClient(fixture.mock);
    await run(llm, fixture.input as { question: string });
    expect(llm.calls[2]!.messages!.at(-1)).toEqual({ role: "user", content: recipe.prompt("reminder") });
  });
});
