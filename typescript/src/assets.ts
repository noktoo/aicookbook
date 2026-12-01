// Loads the shared, language-neutral recipe assets (prompts, schemas, config, fixtures).
import { existsSync, readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

export type Json = Record<string, unknown>;

const DEFAULT_DIR = resolve(dirname(fileURLToPath(import.meta.url)), "../../recipes");

export function recipesDir(): string {
  return process.env.COOKBOOK_RECIPES_DIR ?? DEFAULT_DIR;
}

export interface FixtureCase {
  id: string;
  input: Json;
  mock: Record<string, unknown>;
  expect: unknown;
}

export class Recipe {
  readonly root: string;

  constructor(path: string) {
    this.root = join(recipesDir(), path);
    if (!existsSync(this.root)) throw new Error(`Recipe folder not found: ${this.root}`);
  }

  prompt(name: string, variables: Record<string, string | number> = {}): string {
    return render(readFileSync(join(this.root, "prompts", `${name}.md`), "utf-8").trim(), variables);
  }

  schema(name: string): Json {
    return this.jsonFile(join("schemas", `${name}.json`));
  }

  config<T = Json>(): T {
    return this.jsonFile("config.json") as T;
  }

  cases(): FixtureCase[] {
    return this.jsonFile(join("fixtures", "cases.json")) as unknown as FixtureCase[];
  }

  /** Any other JSON asset of the recipe, e.g. an eval's golden set. */
  json<T = Json>(relative: string): T {
    return JSON.parse(readFileSync(join(this.root, relative), "utf-8")) as T;
  }

  private jsonFile(relative: string): Json {
    return JSON.parse(readFileSync(join(this.root, relative), "utf-8")) as Json;
  }
}

/** Replaces {{name}} placeholders. Unknown placeholders are an error, not silently kept. */
export function render(template: string, variables: Record<string, string | number>): string {
  return template.replace(/\{\{(\w+)\}\}/g, (_, key: string) => {
    if (!(key in variables)) throw new Error(`Missing template variable: ${key}`);
    return String(variables[key]);
  });
}

/** Formats a date like "Monday, November 30, 2026" regardless of the host locale. */
export function todayText(date = new Date()): string {
  return new Intl.DateTimeFormat("en-US", {
    weekday: "long",
    month: "long",
    day: "numeric",
    year: "numeric",
  }).format(date);
}
