# Porting guide

Every language implementation follows the same rules, so recipes behave the same everywhere and share one set of tests. The reasoning behind these rules is in [the ADRs](adr/README.md).

## 1. Shared assets are the source of truth

For each recipe under `recipes/<path>/`:

| Asset | Rule |
|-------|------|
| `README.md` | Language-neutral spec: steps, control logic, input and result shape. |
| `prompts/*.md` | Prompt templates. Load at runtime, trim surrounding whitespace, replace `{{name}}`. Never copy prompts into code. |
| `schemas/*.json` | JSON Schema for each structured output. The file name (without `.json`) is the **schema name**. |
| `config.json` | Thresholds and constants. |
| `fixtures/cases.json` | Test cases: `input`, `mock` responses, `expect`ed result (subset match). |

Implementations find the assets through the environment variable `COOKBOOK_RECIPES_DIR` (default: `../recipes`, relative to the language folder).

Schemas use only features that **both** providers' strict modes support: `type` (including `["string","null"]`), `properties`, `required` (every property), `additionalProperties: false`, `items`, `enum`, `description`. No `minimum`/`maximum`/`format`: put such constraints in the description and check them in code.

## 2. One small LLM abstraction

```text
interface LlmClient {
  completeJson(system: string, user: string, schemaName: string, schema: JsonObject) -> JsonObject
}
```

| Provider | Implementation |
|----------|----------------|
| `anthropic` | Messages API with native structured outputs: `output_config.format = { type: "json_schema", schema }`. Parse the first text block as JSON. |
| `openai` | Responses API: `instructions = system`, `input = user`, `text.format = { type: "json_schema", name: schemaName, schema, strict: true }`. Parse `output_text`. |
| `mock` (tests only, built directly from a fixture) | Returns `mock[schemaName]`. If the value is an array, return its items one after another. Fail loudly on unknown schema names or when the items run out. |

The factory reads `LLM_PROVIDER` (`anthropic` \| `openai`), `LLM_MODEL` (optional) and the provider SDK's usual key variable (`ANTHROPIC_API_KEY`, `OPENAI_API_KEY`).

Default models: `claude-sonnet-5-5` and `gpt-5.4-mini`. Override them with `LLM_MODEL`.

Why not a framework (LangChain, Semantic Kernel, Spring AI …)? The cookbook shows the patterns with **official SDKs and plain code**. Frameworks are a valid choice in production, but they hide what these recipes are meant to show.

## 3. Workflows are plain functions

- Signature: `run(llm, input) -> result`, with `input` and `result` exactly as described in the recipe's README.
- JSON field names stay `snake_case` in every language, so results can be compared across languages and the HTTP contract stays the same. Use attributes or naming strategies (`[JsonPropertyName]`, Jackson `SNAKE_CASE`) instead of renaming.
- No global client and no state carried between runs.
- Each language has one registry that maps a recipe **id** to its `run` function. Ids are the folder names: `01-prompt-chaining` for `recipes/workflows/01-prompt-chaining`, and `eval-<name>` for `recipes/evals/<name>` (helper `recipePath(id)`). CLI, server and tests all go through this registry.
- Log every step (start, schema name, decision) through the language's standard logger.

## 4. Tests

Each implementation has one parameterised test per recipe that:

1. loads `fixtures/cases.json`,
2. runs the workflow with a `mock` client built from `case.mock`,
3. checks `case.expect` against the result as a **subset**: objects must contain at least the expected keys, arrays must have the same length and match element by element, scalars must be equal, `null` must be `null`.

These tests need no API key and run in CI. Live calls against a real provider are a separate, manual step (`LLM_PROVIDER=anthropic make run`).

## 5. HTTP contract (for the Angular client)

Any backend can serve the UI if it implements:

```text
GET  /api/recipes                         -> [{ "id": "01-prompt-chaining", "title": "...", "input_example": {...} }]
POST /api/recipes/{id}/run   body: input  -> 200 result | 400 { "error": "..." } | 502 { "error": "..." }
```

Today the TypeScript server implements it (`typescript/src/server.ts`).
