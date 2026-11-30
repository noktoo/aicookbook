// HTTP contract for UI clients (see docs/porting-guide.md, section 5).
//   GET  /api/recipes
//   POST /api/recipes/{id}/run   body: input JSON
// API keys stay on the server; the browser never talks to an LLM provider directly.
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { Recipe, type Json } from "./assets.js";
import { createClient, LlmError, type LlmClient } from "./llm.js";
import { WORKFLOWS, recipePath, runWorkflow } from "./workflows/index.js";

const MAX_BODY_BYTES = 64 * 1024;

export function listRecipes(): Json[] {
  return Object.keys(WORKFLOWS).map((id) => {
    const recipe = new Recipe(recipePath(id));
    const heading = readFileSync(join(recipe.root, "README.md"), "utf-8").split("\n")[0] ?? id;
    // Evals default to their golden set, so their example input is empty
    const { today: _today, ...example } = recipe.cases()[0]!.input;
    const input_example = id.startsWith("eval-") ? {} : example;
    return { id, title: heading.replace(/^#\s*/, ""), input_example };
  });
}

function send(res: ServerResponse, status: number, body: unknown): void {
  res.writeHead(status, { "content-type": "application/json; charset=utf-8" });
  res.end(JSON.stringify(body));
}

async function readJson(req: IncomingMessage): Promise<Json> {
  let size = 0;
  const chunks: Buffer[] = [];
  for await (const chunk of req) {
    size += (chunk as Buffer).length;
    if (size > MAX_BODY_BYTES) throw new SyntaxError("request body too large");
    chunks.push(chunk as Buffer);
  }
  const parsed: unknown = JSON.parse(Buffer.concat(chunks).toString("utf-8") || "{}");
  if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) throw new SyntaxError("body must be a JSON object");
  return parsed as Json;
}

export function createApp(llmFactory: () => LlmClient = () => createClient()) {
  return createServer(async (req, res) => {
    try {
      const url = new URL(req.url ?? "/", "http://localhost");
      if (req.method === "GET" && url.pathname === "/api/recipes") return send(res, 200, listRecipes());

      const match = /^\/api\/recipes\/([\w-]+)\/run$/.exec(url.pathname);
      if (req.method === "POST" && match) {
        const id = match[1]!;
        if (!(id in WORKFLOWS)) return send(res, 404, { error: `unknown recipe ${id}` });
        const input = await readJson(req);
        return send(res, 200, await runWorkflow(id, llmFactory(), input));
      }
      send(res, 404, { error: "not found" });
    } catch (error) {
      console.error(error);
      if (error instanceof SyntaxError) return send(res, 400, { error: error.message });
      if (error instanceof LlmError) return send(res, 502, { error: error.message });
      send(res, 500, { error: "internal error" });
    }
  });
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const port = Number(process.env.PORT ?? 3000);
  createApp().listen(port, () => console.info(`cookbook API on http://localhost:${port}`));
}
