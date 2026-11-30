// Runs every shared fixture case against the TypeScript implementation with the mock client.
import { describe, expect, it } from "vitest";
import { Recipe, render } from "../src/assets.js";
import { LlmError, MockClient } from "../src/llm.js";
import { WORKFLOWS, recipePath, runWorkflow } from "../src/workflows/index.js";

function assertSubset(expected: unknown, actual: unknown, path = "$"): void {
  if (expected !== null && typeof expected === "object" && !Array.isArray(expected)) {
    expect(actual, `${path}: expected object`).toBeTypeOf("object");
    for (const [key, value] of Object.entries(expected)) {
      expect(actual, `${path}.${key}: missing`).toHaveProperty([key]);
      assertSubset(value, (actual as Record<string, unknown>)[key], `${path}.${key}`);
    }
  } else if (Array.isArray(expected)) {
    expect(Array.isArray(actual) && actual.length === expected.length, `${path}: array length`).toBe(true);
    expected.forEach((e, i) => assertSubset(e, (actual as unknown[])[i], `${path}[${i}]`));
  } else {
    expect(actual, path).toEqual(expected);
  }
}

for (const id of Object.keys(WORKFLOWS)) {
  describe(id, () => {
    for (const fixture of new Recipe(recipePath(id)).cases()) {
      it(fixture.id, async () => {
        const result = await runWorkflow(id, new MockClient(fixture.mock), fixture.input);
        assertSubset(fixture.expect, result);
      });
    }
  });
}

describe("details", () => {
  it("passes the date and the previous step's output along the chain", async () => {
    const fixture = new Recipe("workflows/01-prompt-chaining").cases()[0]!;
    const llm = new MockClient(fixture.mock);
    await runWorkflow("01-prompt-chaining", llm, fixture.input);
    expect(llm.calls[0]!.system).toContain(fixture.input.today as string);
    expect(llm.calls[1]!.user).toBe((fixture.mock.event_extraction as { description: string }).description);
  });

  it("lets workers see previous sections", async () => {
    const fixture = new Recipe("workflows/04-orchestrator-workers").cases()[0]!;
    const llm = new MockClient(fixture.mock);
    await runWorkflow("04-orchestrator-workers", llm, fixture.input);
    const workers = llm.calls.filter((c) => c.schemaName === "section_content");
    expect(workers[0]!.user).toContain("This is the first section.");
    expect(workers[1]!.user).toContain("=== Introduction ===");
  });

  it("gives the generator the previous feedback", async () => {
    const fixture = new Recipe("workflows/05-evaluator-optimizer").cases()[0]!;
    const llm = new MockClient(fixture.mock);
    await runWorkflow("05-evaluator-optimizer", llm, fixture.input);
    const generators = llm.calls.filter((c) => c.schemaName === "draft");
    expect(generators[0]!.user).toContain("None yet.");
    expect(generators[1]!.user).toContain((fixture.mock.evaluation as { feedback: string }[])[0]!.feedback);
  });

  it("memory sends the full history", async () => {
    const fixture = new Recipe("building-blocks/02-memory").cases()[0]!;
    const llm = new MockClient(fixture.mock);
    await runWorkflow("bb-02-memory", llm, fixture.input);
    const input = fixture.input as { history: unknown[]; message: string };
    expect(llm.calls[0]!.messages).toEqual([...input.history, { role: "user", content: input.message }]);
  });

  it("tools loop returns tool results to the model", async () => {
    const fixture = new Recipe("building-blocks/03-tools").cases()[0]!;
    const llm = new MockClient(fixture.mock);
    await runWorkflow("bb-03-tools", llm, fixture.input);
    const second = llm.calls[1]!.messages!;
    expect(second.map((m) => m.role)).toEqual(["user", "assistant", "tool"]);
    expect(second[2]).toMatchObject({ tool_call_id: "call_1" });
    expect(JSON.parse((second[2] as { content: string }).content)).toMatchObject({ status: "shipped" });
  });

  it("fails on missing template variables", () => {
    expect(() => render("Hello {{name}}", {})).toThrow();
  });

  it("fails when mock responses run out", async () => {
    await expect(new MockClient({}).completeJson("s", "u", "unknown")).rejects.toBeInstanceOf(LlmError);
  });
});
