// Agent runtime details the fixtures do not show directly: context isolation and the shared tool budget.
import { describe, expect, it } from "vitest";
import { Recipe, type Json } from "../src/assets.js";
import { MockClient } from "../src/llm.js";
import { runWorkflow } from "../src/workflows/index.js";

describe("agents", () => {
  it("a subagent sees only its task", async () => {
    const recipe = new Recipe("agents/multi-agent");
    const fixture = recipe.cases().find((c) => c.id === "research-refund-draft-review")!;
    const llm = new MockClient(fixture.mock);
    await runWorkflow("agent-multi-agent", llm, fixture.input);
    const chats = llm.calls.filter((c) => c.schemaName === "chat");
    const task = (fixture.mock.chat as { tool_calls: { arguments: { task: string } }[] }[])[0]!.tool_calls[0]!.arguments
      .task;
    expect(chats[1]!.system).toBe(recipe.prompt("researcher"));
    expect(chats[1]!.messages).toEqual([{ role: "user", content: task }]);
    const back = chats[4]!.messages!.at(-1)!;
    expect(back.role).toBe("tool");
    expect(back.content).not.toContain("check_payment_gateway");
  });

  it("enforces the tool budget", async () => {
    const fixture = new Recipe("agents/harness").cases().find((c) => c.id === "invented-refund-id-is-rejected")!;
    const flood = {
      text: null,
      tool_calls: Array.from({ length: 25 }, (_, i) => ({
        id: `c${i}`,
        name: "list_files",
        arguments: { pattern: null },
      })),
    };
    const chat = [flood, ...(fixture.mock.chat as unknown[]).slice(-1)];
    const result = (await runWorkflow("agent-harness", new MockClient({ chat }), fixture.input)) as {
      status: string;
      tool_calls: { decision: string; result: Json }[];
    };
    const decisions = result.tool_calls.map((c) => c.decision);
    expect(decisions.slice(0, 20)).toEqual(Array(20).fill("executed"));
    expect(decisions.slice(20, 25)).toEqual(Array(5).fill("blocked"));
    expect(result.tool_calls[20]!.result).toEqual({ error: "tool call budget of 20 exhausted; finish now" });
    expect(result.status).toBe("finished");
  });
});
