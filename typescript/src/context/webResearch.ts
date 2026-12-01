// Web research: internal handbook + web search + page fetch, with a domain allowlist and verified citations.
// Spec: recipes/context/web-research
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { runLoop, type Decision } from "../agents/runtime.js";
import { Recipe, type Json } from "../assets.js";
import { Bm25, chunkMarkdown, rank, type Chunk } from "../knowledge/hybridRetrieval.js";
import type { LlmClient, ToolDefinition } from "../llm.js";
import { tokenize } from "../text.js";

const recipe = new Recipe("context/web-research");
const hybrid = new Recipe("knowledge/hybrid-retrieval");

interface Config {
  max_steps: number;
  allowed_domains: string[];
  handbook_results: number;
  search_results: number;
  max_page_chars: number;
  fetch_timeout_seconds: number;
  max_fetch_bytes: number;
}
interface HybridConfig {
  bm25: { k1: number; b: number };
  stopwords: string[];
}
export interface SearchResult {
  title: string;
  url: string;
  snippet: string;
}

const ENTITIES: [string, string][] = [
  ["&nbsp;", " "],
  ["&lt;", "<"],
  ["&gt;", ">"],
  ["&quot;", '"'],
  ["&#39;", "'"],
  ["&amp;", "&"],
];

/** Scripts, styles and comments removed; block ends become line breaks; tags removed; a few entities decoded. */
export function htmlToText(html: string): string {
  let text = html.replace(/<(script|style)\b[^>]*>[\s\S]*?<\/\1\s*>/gi, " ").replace(/<!--[\s\S]*?-->/g, " ");
  text = text.replace(
    /<br\s*\/?>|<\/(p|div|h[1-6]|li|tr|title|article|section|main|nav|header|footer|ul|ol|table)\s*>/gi,
    "\n",
  );
  text = text.replace(/<[^>]*>/g, "");
  for (const [entity, char] of ENTITIES) text = text.replaceAll(entity, char);
  return text
    .split("\n")
    .map((line) => line.replace(/[ \t\r\f\v]+/g, " ").trim())
    .filter((l) => l)
    .join("\n");
}

export function pageTitle(html: string): string {
  const match = /<title[^>]*>([\s\S]*?)<\/title\s*>/i.exec(html);
  return match ? htmlToText(match[1]!) : "";
}

const normalize = (text: string) => text.replace(/[*`]/g, "").replace(/\s+/g, " ").trim();

export interface WebBackend {
  search(query: string, count: number): Promise<SearchResult[]>;
  fetch(url: string): Promise<string>;
}

export class PageNotFound extends Error {}

function terms(stopwords: Set<string>, text: string): string[] {
  return tokenize(text).filter((t) => !stopwords.has(t));
}

/** A fixed snapshot of a few pages (web/pages.json): deterministic tests and demos without network or keys. */
export class OfflineWeb implements WebBackend {
  private readonly pages = recipe.json<Record<string, { title: string; html: string }>>("web/pages.json");
  private readonly urls = Object.keys(this.pages).sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
  private readonly texts = new Map(this.urls.map((u) => [u, htmlToText(this.pages[u]!.html)]));
  private readonly stopwords: Set<string>;
  private readonly bm25: Bm25;

  constructor() {
    const config = hybrid.config<HybridConfig>();
    this.stopwords = new Set(config.stopwords);
    this.bm25 = new Bm25(
      this.urls.map((u) => terms(this.stopwords, this.texts.get(u)!)),
      config.bm25.k1,
      config.bm25.b,
    );
  }

  async search(query: string, count: number): Promise<SearchResult[]> {
    return rank(this.urls, this.bm25.scores(terms(this.stopwords, query)), true)
      .slice(0, count)
      .map((u) => ({ title: this.pages[u]!.title, url: u, snippet: [...this.texts.get(u)!].slice(0, 200).join("") }));
  }

  async fetch(url: string): Promise<string> {
    const page = Object.hasOwn(this.pages, url) ? this.pages[url] : undefined;
    if (!page) throw new PageNotFound(url);
    return page.html;
  }
}

/** Real HTTP fetches and Brave Search (BRAVE_API_KEY). Redirects are not followed; size and time are capped. */
export class LiveWeb implements WebBackend {
  constructor(
    private readonly timeoutMs: number,
    private readonly maxBytes: number,
  ) {}

  async search(query: string, count: number): Promise<SearchResult[]> {
    const key = process.env.BRAVE_API_KEY;
    if (!key) throw new Error("web_search needs BRAVE_API_KEY (or WEB_BACKEND=offline)");
    const url = `https://api.search.brave.com/res/v1/web/search?${new URLSearchParams({ q: query, count: String(count) })}`;
    const response = await fetch(url, {
      headers: { Accept: "application/json", "X-Subscription-Token": key },
      signal: AbortSignal.timeout(this.timeoutMs),
    });
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const data = (await response.json()) as {
      web?: { results?: { title?: string; url?: string; description?: string }[] };
    };
    return (data.web?.results ?? []).map((r) => ({
      title: r.title ?? "",
      url: r.url ?? "",
      snippet: htmlToText(r.description ?? ""),
    }));
  }

  async fetch(url: string): Promise<string> {
    // A redirect could leave the allowlist, so it is not followed
    const response = await fetch(url, {
      redirect: "manual",
      headers: { "User-Agent": "polyglot-ai-cookbook/1.0" },
      signal: AbortSignal.timeout(this.timeoutMs),
    });
    if (response.status === 404) throw new PageNotFound(url);
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const bytes = new Uint8Array(await response.arrayBuffer()).slice(0, this.maxBytes);
    return new TextDecoder().decode(bytes);
  }
}

/** The tools of one research run: handbook search, web search and fetch, and the citation check. */
export class Research {
  readonly config = recipe.config<Config>();
  readonly allowed: string[];
  readonly sections: Chunk[];
  readonly fetched = new Map<string, string>();
  readonly usedSections: string[] = [];
  private readonly byId: Map<string, Chunk>;
  private readonly stopwords: Set<string>;
  private readonly bm25: Bm25;

  constructor(private readonly web: WebBackend) {
    const env = process.env.WEB_ALLOWED_DOMAINS;
    this.allowed = env ? env.split(",").map((d) => d.trim().toLowerCase()) : this.config.allowed_domains;
    const hc = hybrid.config<HybridConfig>();
    this.stopwords = new Set(hc.stopwords);
    this.sections = chunkMarkdown("handbook.md", readFileSync(join(recipe.root, "handbook.md"), "utf-8"));
    this.byId = new Map(this.sections.map((s) => [s.id, s]));
    this.bm25 = new Bm25(
      this.sections.map((s) => terms(this.stopwords, `${s.title}\n${s.body}`)),
      hc.bm25.k1,
      hc.bm25.b,
    );
  }

  /** Egress control in code: https only, and the host must be an allowed domain or a subdomain of one. */
  checkUrl(url: string): string | null {
    if (url.slice(0, 8).toLowerCase() !== "https://") return "only https URLs are allowed";
    let host: string;
    try {
      host = new URL(url).hostname.toLowerCase();
    } catch {
      return `invalid url: ${url}`;
    }
    if (!host) return `invalid url: ${url}`;
    return this.allowed.some((d) => host === d || host.endsWith(`.${d}`)) ? null : `domain not allowed: ${host}`;
  }

  searchHandbook(query: string): Json {
    const ids = this.sections.map((s) => s.id);
    const top = rank(ids, this.bm25.scores(terms(this.stopwords, query)), true).slice(0, this.config.handbook_results);
    for (const id of top) if (!this.usedSections.includes(id)) this.usedSections.push(id);
    return { sections: top.map((id) => ({ id, title: this.byId.get(id)!.title, text: this.byId.get(id)!.body })) };
  }

  async webSearch(query: string): Promise<Json> {
    let results: SearchResult[];
    try {
      results = await this.web.search(query, this.config.search_results);
    } catch (e) {
      return { error: `web search failed: ${(e as Error).message}` };
    }
    const allowed = results.filter((r) => this.checkUrl(r.url) === null);
    return { results: allowed, filtered: results.length - allowed.length };
  }

  async fetchPage(url: string): Promise<Json> {
    const problem = this.checkUrl(url);
    if (problem) return { error: problem };
    let html: string;
    try {
      html = await this.web.fetch(url);
    } catch (e) {
      return e instanceof PageNotFound
        ? { error: `page not found: ${url}` }
        : { error: `fetch failed: ${(e as Error).message}` };
    }
    const text = htmlToText(html);
    const shown = [...text].slice(0, this.config.max_page_chars).join("");
    this.fetched.set(url, shown);
    return { url, title: pageTitle(html), text: shown, truncated: [...text].length > this.config.max_page_chars };
  }

  readonly execute = async (name: string, args: Json): Promise<[Json, Decision]> => {
    let result: Json;
    if (name === "search_handbook") result = this.searchHandbook(String(args.query ?? ""));
    else if (name === "web_search") result = await this.webSearch(String(args.query ?? ""));
    else if (name === "fetch_page") result = await this.fetchPage(String(args.url ?? ""));
    else return [{ error: `unknown tool: ${name}` }, "blocked"];
    return [result, "error" in result ? "blocked" : "executed"];
  };

  /** Grounding check: handbook quotes against the section, web quotes against a page fetched in this run. */
  readonly verify = (answer: Json): string[] => {
    const problems: string[] = [];
    ((answer.citations as { source: string; ref: string; quote: string }[] | undefined) ?? []).forEach((c, i) => {
      const quote = normalize(c.quote);
      if (!quote) problems.push(`citation ${i}: empty quote`);
      else if (c.source === "handbook") {
        const section = this.byId.get(c.ref);
        if (!section) problems.push(`citation ${i}: unknown handbook section ${c.ref}`);
        else if (!normalize(`${section.title}\n${section.body}`).includes(quote))
          problems.push(`citation ${i}: quote not found in section ${c.ref}`);
      } else if (!this.fetched.has(c.ref)) problems.push(`citation ${i}: page ${c.ref} was not fetched in this run`);
      else if (!normalize(this.fetched.get(c.ref)!).includes(quote))
        problems.push(`citation ${i}: quote not found on page ${c.ref}`);
    });
    return problems;
  };
}

/** WEB_BACKEND: offline (default; the snapshot in web/pages.json) or live (HTTP + Brave Search). */
export function createWeb(): WebBackend {
  const config = recipe.config<Config>();
  return (process.env.WEB_BACKEND ?? "offline").toLowerCase() === "live"
    ? new LiveWeb(config.fetch_timeout_seconds * 1000, config.max_fetch_bytes)
    : new OfflineWeb();
}

export async function run(llm: LlmClient, input: { question: string }): Promise<Json> {
  const research = new Research(createWeb());
  const outcome = await runLoop(
    llm,
    recipe.prompt("system"),
    input.question,
    recipe.json<ToolDefinition[]>("tools.json"),
    research.execute,
    research.config.max_steps,
    "submit_answer",
    research.verify,
    recipe.prompt("reminder"),
  );
  const final = outcome.final as { answer: string; citations: Json[] } | null;
  const citations = final?.citations ?? [];
  return {
    status: outcome.status,
    answer: final?.answer ?? null,
    citations,
    grounded: citations.length > 0,
    steps: outcome.steps,
    sources: { handbook: research.usedSections, web: [...research.fetched.keys()] },
    tool_calls: outcome.tool_calls,
  };
}
