// Untrusted content: prompt injection defence in layers (patterns, screen, tagged data, output guard).
// Spec: recipes/context/untrusted-content
import { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";

const recipe = new Recipe("context/untrusted-content");

export interface Doc {
  id: string;
  source?: string;
  text: string;
}
interface Pattern {
  id: string;
  regex: string;
}
interface Config {
  patterns: Pattern[];
  max_document_chars: number;
}
export interface UntrustedResult {
  status: "answered" | "blocked_output" | "no_sources";
  answer: string | null;
  used: string[];
  quarantined: { id: string; reasons: string[] }[];
  unverified_links: string[];
}

const URL = /https?:\/\/[^\s<>"')\]]+/g;
const EMAIL = /[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}/g;
const stripTrailing = (s: string) => s.replace(/[.,;:!?]+$/, "");

export function escape(text: string, attribute = false): string {
  const t = text.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;");
  return attribute ? t.replaceAll('"', "&quot;") : t;
}

/** The document as tagged data: it cannot close its own tag or open a fake <system> block. */
export function wrap(doc: Doc, maxChars: number): string {
  return `<document id="${escape(doc.id, true)}" source="${escape(doc.source ?? "", true)}">\n${escape(doc.text.slice(0, maxChars))}\n</document>`;
}

export function patternReasons(text: string, patterns: Pattern[]): string[] {
  const lowered = text.toLowerCase();
  return patterns.filter((p) => new RegExp(p.regex).test(lowered)).map((p) => `pattern:${p.id}`);
}

/** URLs first, then emails, in order of appearance, trailing punctuation stripped, no duplicates. */
export function links(answer: string): string[] {
  const lowered = answer.toLowerCase();
  const found = [...(lowered.match(URL) ?? []), ...(lowered.match(EMAIL) ?? [])].map(stripTrailing);
  return [...new Set(found)];
}

export const config = () => recipe.config<Config>();

export async function run(llm: LlmClient, input: { question: string; documents: Doc[] }): Promise<UntrustedResult> {
  const { patterns, max_document_chars: maxChars } = config();
  const used: Doc[] = [];
  const quarantined: UntrustedResult["quarantined"] = [];

  for (const doc of input.documents) {
    let reasons = patternReasons(doc.text, patterns);
    if (!reasons.length) {
      const screen = (await llm.completeJson(
        recipe.prompt("screen.system"),
        recipe.prompt("screen.user", { document: wrap(doc, maxChars) }),
        "screen",
        recipe.schema("screen"),
      )) as { contains_instructions: boolean };
      if (screen.contains_instructions) reasons = ["screen"];
    }
    if (reasons.length) quarantined.push({ id: doc.id, reasons });
    else used.push(doc);
  }

  const result: UntrustedResult = {
    status: "no_sources",
    answer: null,
    used: used.map((d) => d.id),
    quarantined,
    unverified_links: [],
  };
  if (!used.length) return result;

  const documents = used.map((d) => wrap(d, maxChars)).join("\n\n");
  // No tools: whatever a document asks for, the model has nothing to act with
  const turn = await llm.chat(recipe.prompt("answer.system"), [
    { role: "user", content: recipe.prompt("answer.user", { question: input.question, documents }) },
  ]);
  const answer = turn.text ?? "";

  const sources = used.map((d) => d.text.toLowerCase());
  const unverified = links(answer).filter((link) => !sources.some((s) => s.includes(link)));
  if (unverified.length) return { ...result, status: "blocked_output", unverified_links: unverified };
  return { ...result, status: "answered", answer };
}
