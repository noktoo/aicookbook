import type { AddressInfo } from "node:net";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { Recipe } from "../src/assets.js";
import { MockClient } from "../src/llm.js";
import { createApp } from "../src/server.js";

const fixture = new Recipe("workflows/03-parallelization").cases()[0]!;
const app = createApp(() => new MockClient(fixture.mock));
let base = "";

beforeAll(async () => {
  await new Promise<void>((resolve) => app.listen(0, "127.0.0.1", resolve));
  base = `http://127.0.0.1:${(app.address() as AddressInfo).port}`;
});
afterAll(() => void app.close());

describe("HTTP contract", () => {
  it("lists recipes with title and example input", async () => {
    const recipes = await (await fetch(`${base}/api/recipes`)).json();
    expect(recipes).toHaveLength(17);
    expect(recipes[5]).toMatchObject({ id: "eval-routing-accuracy", input_example: {} });
    expect(recipes[0]).toMatchObject({ id: "01-prompt-chaining", title: "01 · Prompt chaining" });
    expect(recipes[0].input_example).not.toHaveProperty("today");
  });

  it("runs a recipe", async () => {
    const res = await fetch(`${base}/api/recipes/03-parallelization/run`, {
      method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(fixture.input),
    });
    expect(res.status).toBe(200);
    expect(await res.json()).toMatchObject({ valid: true });
  });

  it("rejects invalid JSON and unknown recipes", async () => {
    expect((await fetch(`${base}/api/recipes/03-parallelization/run`, { method: "POST", body: "{" })).status).toBe(400);
    expect((await fetch(`${base}/api/recipes/99-nope/run`, { method: "POST", body: "{}" })).status).toBe(404);
  });
});
