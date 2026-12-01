// Agentic RAG: the model searches the notes itself (list_files, grep, read_file) and submits a cited answer.
// Spec: recipes/knowledge/agentic-rag
import { existsSync, readdirSync, readFileSync, realpathSync, statSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { Recipe, type Json } from "../assets.js";
import type { LlmClient, Message, ToolDefinition } from "../llm.js";

const recipe = new Recipe("knowledge/agentic-rag");

export interface Config {
  notes_dir: string;
  max_steps: number;
  max_pattern_length: number;
  grep_default_results: number;
  grep_max_results: number;
  grep_max_context: number;
  read_max_lines: number;
}

export interface Citation {
  file: string;
  line: number;
  quote: string;
}

function splitLines(text: string): string[] {
  const lines = text.replaceAll("\r\n", "\n").split("\n");
  return lines.at(-1) === "" ? lines.slice(0, -1) : lines;
}

// Markdown emphasis and code marks are ignored when comparing quotes
const normalize = (text: string) => text.replace(/[*`]/g, "").replace(/\s+/g, " ").trim();

function globRegex(pattern: string): RegExp {
  const body = [...pattern]
    .map((c) => (c === "*" ? ".*" : c === "?" ? "." : c.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")))
    .join("");
  return new RegExp(`^${body}$`, "i");
}

const isInt = (v: unknown): v is number => Number.isInteger(v);

/** The tools over one notes folder. Every result is a JSON object; errors are { error }, never exceptions. */
export class NotesTools {
  readonly root: string;

  constructor(
    root: string,
    private readonly config: Config,
  ) {
    this.root = realpathSync(resolve(root));
  }

  private files(): string[] {
    return readdirSync(this.root)
      .filter((name) => statSync(join(this.root, name)).isFile())
      .sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
  }

  /** Sandbox: the model supplies the path, code decides whether it is allowed. */
  private resolvePath(path: string): string | null {
    if (!path) return null;
    let target = resolve(this.root, path);
    if (existsSync(target)) target = realpathSync(target);
    return dirname(target) === this.root ? target : null;
  }

  private readLines(path: string): { lines: string[] } | { error: string } {
    const target = this.resolvePath(path);
    if (target === null) return { error: `path is outside the notes directory: ${path}` };
    if (!existsSync(target) || !statSync(target).isFile()) return { error: `file not found: ${path}` };
    return { lines: splitLines(readFileSync(target, "utf-8")) };
  }

  listFiles(pattern: string | null = null): Json {
    const glob = pattern || "*.md";
    if (glob.includes("/") || glob.includes("\\") || glob.includes("..")) {
      return { error: "pattern must be a file name glob without path separators" };
    }
    const rx = globRegex(glob);
    return { files: this.files().filter((name) => rx.test(name)) };
  }

  grep(pattern: string, maxResults: number | null = null, context: number | null = null): Json {
    const c = this.config;
    const max = maxResults ?? c.grep_default_results;
    const ctx = context ?? 0;
    if (!pattern) return { error: "pattern must not be empty" };
    if (pattern.length > c.max_pattern_length)
      return { error: `pattern must be at most ${c.max_pattern_length} characters` };
    if (!isInt(max) || max < 1 || max > c.grep_max_results)
      return { error: `max_results must be between 1 and ${c.grep_max_results}` };
    if (!isInt(ctx) || ctx < 0 || ctx > c.grep_max_context)
      return { error: `context must be between 0 and ${c.grep_max_context}` };
    let rx: RegExp;
    try {
      rx = new RegExp(pattern, "i");
    } catch {
      return { error: `invalid pattern: ${pattern}` };
    }

    const out: string[] = [];
    let found = 0;
    for (const name of this.files().filter((n) => n.endsWith(".md"))) {
      const lines = splitLines(readFileSync(join(this.root, name), "utf-8"));
      const hits: number[] = [];
      lines.forEach((line, i) => {
        if (rx.test(line)) {
          found++;
          if (found <= max) hits.push(i);
        }
      });
      const emitted = new Set<number>();
      for (const i of hits) {
        for (let j = Math.max(0, i - ctx); j <= Math.min(lines.length - 1, i + ctx); j++) {
          if (emitted.has(j)) continue;
          emitted.add(j);
          const sep = hits.includes(j) ? ":" : "-";
          const text = lines[j]!.trim();
          out.push(`${name}${sep}${j + 1}${sep}` + (text ? ` ${text}` : ""));
        }
      }
    }
    return { matches: out, truncated: found > max };
  }

  readFile(path: string, offset: number | null = null, limit: number | null = null): Json {
    const maxLines = this.config.read_max_lines;
    const start = offset ?? 1;
    const count = limit ?? maxLines;
    const read = this.readLines(path);
    if ("error" in read) return read;
    const { lines } = read;
    if (!isInt(start) || start < 1) return { error: "offset must be 1 or greater" };
    if (!isInt(count) || count < 1 || count > maxLines) return { error: `limit must be between 1 and ${maxLines}` };
    if (start > lines.length) return { error: `offset ${start} is past the end of ${path} (${lines.length} lines)` };
    const end = Math.min(start + count - 1, lines.length);
    const content = lines
      .slice(start - 1, end)
      .map((line, i) => `${start + i}: ${line}`)
      .join("\n");
    return { path, total_lines: lines.length, start, end, content };
  }

  /** Grounding check: every quote must really be in that file at that line. */
  verify(citations: Citation[]): Json[] {
    const problems: Json[] = [];
    citations.forEach((citation, index) => {
      const reason = this.check(citation);
      if (reason) problems.push({ index, file: citation.file, line: citation.line, reason });
    });
    return problems;
  }

  private check(citation: Citation): string | null {
    const read = this.readLines(citation.file);
    if ("error" in read) return "unknown file";
    const quote = normalize(citation.quote);
    if (!quote) return "empty quote";
    const { line } = citation;
    if (!isInt(line) || line < 1 || line > read.lines.length) return "line out of range";
    const span = citation.quote.trim().split("\n").length;
    const window = normalize(read.lines.slice(line - 1, line - 1 + span).join(" "));
    return window.includes(quote) ? null : "quote not found at that line";
  }

  execute(name: string, args: Json): Json {
    switch (name) {
      case "list_files":
        return this.listFiles((args.pattern as string | null) ?? null);
      case "grep":
        return this.grep(
          (args.pattern as string) ?? "",
          (args.max_results as number | null) ?? null,
          (args.context as number | null) ?? null,
        );
      case "read_file":
        return this.readFile(
          (args.path as string) ?? "",
          (args.offset as number | null) ?? null,
          (args.limit as number | null) ?? null,
        );
      case "submit_answer": {
        const problems = this.verify((args.citations as Citation[]) ?? []);
        return problems.length
          ? { error: "some citations could not be verified; fix or drop them", unverified: problems }
          : { accepted: true };
      }
      default:
        return { error: `unknown tool: ${name}` };
    }
  }
}

export function tools(root?: string): NotesTools {
  const config = recipe.config<Config>();
  return new NotesTools(root ?? join(recipe.root, config.notes_dir), config);
}

export interface AgenticRagResult {
  status: "answered" | "max_steps_reached";
  answer: string | null;
  citations: Citation[];
  grounded: boolean;
  steps: number;
  tool_calls: { name: string; arguments: Json; result: Json }[];
}

export async function run(llm: LlmClient, input: { question: string }): Promise<AgenticRagResult> {
  const notes = tools();
  const system = recipe.prompt("system");
  const definitions = recipe.json<ToolDefinition[]>("tools.json");
  const maxSteps = recipe.config<Config>().max_steps;
  const messages: Message[] = [{ role: "user", content: input.question }];
  const executed: AgenticRagResult["tool_calls"] = [];

  for (let step = 1; step <= maxSteps; step++) {
    const turn = await llm.chat(system, messages, definitions);
    if (!turn.tool_calls.length) {
      // Prose instead of the answer tool: ask once more for the structured, cited answer
      messages.push({ role: "assistant", content: turn.text || "(no answer)" });
      messages.push({ role: "user", content: recipe.prompt("reminder") });
      continue;
    }

    messages.push({ role: "assistant", content: turn.text, tool_calls: turn.tool_calls });
    let final: { answer: string; citations: Citation[] } | null = null;
    for (const call of turn.tool_calls) {
      const result = notes.execute(call.name, call.arguments);
      console.info(`step ${step}: ${call.name}(${JSON.stringify(call.arguments)}) -> ${JSON.stringify(result)}`);
      executed.push({ name: call.name, arguments: call.arguments, result });
      messages.push({ role: "tool", tool_call_id: call.id, content: JSON.stringify(result) });
      if (call.name === "submit_answer" && result.accepted === true && final === null) {
        final = call.arguments as unknown as { answer: string; citations: Citation[] };
      }
    }
    if (final !== null) {
      const citations = final.citations.map(({ file, line, quote }) => ({ file, line, quote }));
      return {
        status: "answered",
        answer: final.answer,
        citations,
        grounded: citations.length > 0,
        steps: step,
        tool_calls: executed,
      };
    }
  }

  console.warn("max steps reached");
  return {
    status: "max_steps_reached",
    answer: null,
    citations: [],
    grounded: false,
    steps: maxSteps,
    tool_calls: executed,
  };
}
