// The web research tools against the shared tool fixtures (offline snapshot backend).
import { describe, expect, it } from "vitest";
import { Recipe, type Json } from "../src/assets.js";
import { OfflineWeb, Research, htmlToText } from "../src/context/webResearch.js";

const cases = new Recipe("context/web-research").json<{ id: string; tool: string; arguments: Json; expect: unknown }[]>(
  "fixtures/tools.json",
);

describe("web research tools", () => {
  for (const c of cases) {
    it(c.id, async () => {
      if (c.tool === "html_to_text") expect(htmlToText(String(c.arguments.html))).toEqual(c.expect);
      else expect((await new Research(new OfflineWeb()).execute(c.tool, c.arguments))[0]).toEqual(c.expect);
    });
  }
});
