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
    expect(recipes).toHaveLength(23);
    expect(recipes[5]).toMatchObject({ id: "eval-routing-accuracy", input_example: {} });
    expect(recipes[0]).toMatchObject({ id: "01-prompt-chaining", title: "01 · Prompt chaining" });
    expect(recipes[0].input_example).not.toHaveProperty("today");
  });

  it("runs a recipe", async () => {
    const res = await fetch(`${base}/api/recipes/03-parallelization/run`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify(fixture.input),
    });
    expect(res.status).toBe(200);
    expect(await res.json()).toMatchObject({ valid: true });
  });

  it("rejects invalid JSON and unknown recipes", async () => {
    expect((await fetch(`${base}/api/recipes/03-parallelization/run`, { method: "POST", body: "{" })).status).toBe(400);
    expect((await fetch(`${base}/api/recipes/99-nope/run`, { method: "POST", body: "{}" })).status).toBe(404);
  });
});

describe("SSE streaming", () => {
  const streaming = createApp(() => new MockClient({ stream: [["Hel", "lo"]] }));
  let url = "";

  beforeAll(async () => {
    await new Promise<void>((resolve) => streaming.listen(0, "127.0.0.1", resolve));
    url = `http://127.0.0.1:${(streaming.address() as AddressInfo).port}/api/recipes`;
  });
  afterAll(() => void streaming.close());

  it("sends delta events, then done with the result", async () => {
    const res = await fetch(`${url}/bb-08-streaming/stream`, {
      method: "POST",
      body: JSON.stringify({ prompt: "hi" }),
    });
    expect(res.status).toBe(200);
    expect(res.headers.get("content-type")).toContain("text/event-stream");
    expect(await res.text()).toBe(
      'event: delta\ndata: {"text":"Hel"}\n\n' +
        'event: delta\ndata: {"text":"lo"}\n\n' +
        'event: done\ndata: {"result":{"answer":"Hello","chunks":2}}\n\n',
    );
  });

  it("marks streaming recipes and rejects the others", async () => {
    const recipes = (await (await fetch(url)).json()) as { id: string; streams: boolean }[];
    expect(recipes.filter((r) => r.streams).map((r) => r.id)).toEqual(["bb-08-streaming"]);
    expect((await fetch(`${url}/bb-01-intelligence/stream`, { method: "POST", body: "{}" })).status).toBe(404);
    expect((await fetch(`${url}/bb-08-streaming/stream`, { method: "POST", body: "{}" })).status).toBe(400);
  });

  it("maps a provider error before the first delta to 502", async () => {
    const failing = createApp(() => new MockClient({ stream: [{ $error: "overloaded" }] }));
    await new Promise<void>((resolve) => failing.listen(0, "127.0.0.1", resolve));
    const port = (failing.address() as AddressInfo).port;
    const res = await fetch(`http://127.0.0.1:${port}/api/recipes/bb-08-streaming/stream`, {
      method: "POST",
      body: JSON.stringify({ prompt: "hi" }),
    });
    expect(res.status).toBe(502);
    failing.close();
  });
});

describe("hardening", () => {
  async function start(options: Parameters<typeof createApp>[1]) {
    const app = createApp(() => new MockClient(fixture.mock), options);
    await new Promise<void>((resolve) => app.listen(0, "127.0.0.1", resolve));
    return { url: `http://127.0.0.1:${(app.address() as AddressInfo).port}/api/recipes`, close: () => app.close() };
  }

  it("requires the bearer token when API_TOKEN is set", async () => {
    const api = await start({ token: "s3cret" });
    try {
      const denied = await fetch(api.url);
      expect(denied.status).toBe(401);
      expect(denied.headers.get("www-authenticate")).toBe("Bearer");
      expect((await fetch(api.url, { headers: { authorization: "Bearer wrong!" } })).status).toBe(401);
      expect((await fetch(api.url, { headers: { authorization: "Bearer s3cret" } })).status).toBe(200);
    } finally {
      api.close();
    }
  });

  it("limits POSTs per client and minute, GETs stay free", async () => {
    const api = await start({ perMinute: 2, now: () => 90_000 }); // 30 s into minute 1
    try {
      const run = () =>
        fetch(`${api.url}/03-parallelization/run`, { method: "POST", body: JSON.stringify(fixture.input) });
      expect((await run()).status).toBe(200);
      expect((await run()).status).toBe(200);
      const limited = await run();
      expect(limited.status).toBe(429);
      expect(limited.headers.get("retry-after")).toBe("30");
      expect((await fetch(api.url)).status).toBe(200);
    } finally {
      api.close();
    }
  });
});
