# Best practices for running LLM workflows in production

The recipes in this repo are deliberately minimal. This page lists what to add before running them in production. Facts about providers change often, so each section links its source. Last checked: **2026-11-30**.

Quick checklist:

- [ ] Timeouts and bounded retries with backoff. Separate handling for 429, 529 and spend-limit errors
- [ ] Per-step model choice and token budgets (`max_tokens`). Prompt caching for long, stable prefixes
- [ ] Tracing per step (OpenTelemetry), with no personal data in logs or traces
- [ ] Golden-set evals that gate prompt and model changes (see `recipes/evals`)
- [ ] Prompt injection treated as unsolved: least-privilege tools, output validation, human approval for side effects
- [ ] Data residency, retention and DPA settled with the provider **before** real data flows

## 1. Choosing a pattern

| Situation | Start with |
|-----------|-----------|
| Fixed, known steps | Prompt chaining (01) |
| Clearly separate input categories | Routing (02) |
| Independent checks or views of the same input | Parallelization (03) |
| Subtasks only known at runtime | Orchestrator–workers (04) |
| Output quality can be judged and improved iteratively | Evaluator–optimizer (05) |
| Open-ended tasks, tool use with unknown step count | An agent (tool loop), only once workflows are not enough |

Rule of thumb: use the simplest pattern that solves the task. Every extra LLM call adds latency, cost and a new failure point. Workflows are easier to test and to reason about than autonomous agents.

## 2. Resilience

- **Timeouts**: set them explicitly per call. Use streaming for long generations (Anthropic recommends streaming for long-running requests to avoid `504 timeout_error`).
- **Retries**: the official SDKs already retry connection errors, 429 and 5xx (including Anthropic's 529) **2 times by default**, configurable via `max_retries`. Don't wrap another unbounded retry loop around that.
- **Tell the errors apart**:
  - `429 rate_limit_error`: you are too fast. Honour `retry-after` and reduce concurrency.
  - `529 overloaded_error`: provider capacity across all users. Back off with jitter, and consider a fallback model or provider.
  - A 429 caused by a **spend limit** is not transient. Alert instead of retrying.
  - `400`: a bug in the request. Never retry.
- **Fallbacks**: a second model or provider behind the same `LlmClient` interface (this repo's abstraction makes that a config change). Test the fallback path. It tends to rot.
- **Idempotency**: workflow steps that trigger side effects (send mail, book, write) must be idempotent or protected by a confirmation step, because retries happen.

## 3. Cost and latency

- **Model per step**: classification, routing and guardrails rarely need the largest model. Make the model configurable per step and measure with evals before downgrading.
- **Token budgets**: set `max_tokens` per step to what the schema needs. Treat `stop_reason = max_tokens` as an error (the recipes already do).
- **Prompt caching**: Anthropic caches the prompt prefix (tools, system, messages) up to a `cache_control` breakpoint; a single top-level `cache_control` (automatic caching, what the recipes send) places it on the last cacheable block and moves it forward as a conversation grows. 5-minute cache writes cost 1.25×, 1-hour writes 2×, and cache reads 0.1× the base input price (less on some models). OpenAI caches long prefixes automatically and bills cached input at a discount. There is a **per-model minimum** cacheable length below which nothing is cached, so check the docs for your model. Put stable content (instructions, examples, reference data) first and variable input last, and watch the cache-read share in the usage summary: it pays off most in agent loops, where every step resends the whole conversation.
- **Batch APIs** for non-interactive workloads (nightly classification, eval runs) are cheaper and have separate limits.
- **Parallelize** independent calls (recipe 03). Latency is then roughly the slowest call instead of the sum.

## 4. Observability

- One trace per workflow run, one span per LLM call, attributes: recipe, step, schema name, model, token usage, stop reason, latency, decision taken (gate, route).
- Follow the **OpenTelemetry GenAI semantic conventions** (`gen_ai.*` attributes, span name `{operation} {model}`). Note that as of 2026 they are still at **Development** status, not Stable, and moved to their own repository (`semantic-conventions-genai`) in June 2026. Pin the version you emit.
- **Do not log prompts and completions by default.** They contain user data. If you need them for debugging, store them separately, access-controlled and with a short retention.
- Track evals and production metrics together: a rising "low confidence" or "unsupported" rate in routing is often the first sign of prompt drift.
- **In this cookbook**: every provider call emits a `{operation} {model}` CLIENT span with `gen_ai.provider.name`, `gen_ai.operation.name`, `gen_ai.request.model` and token usage, and notifies telemetry listeners. The CLIs register a `UsageMeter` and print calls, tokens and estimated cost per model to stderr, using the list prices in `recipes/pricing.json`. Spans are no-ops until you register an OpenTelemetry SDK (Python/TypeScript/Java) or listen to the `polyglot-ai-cookbook` ActivitySource (.NET). See [porting guide §9](porting-guide.md#9-telemetry).

## 5. Quality: evals and prompt versioning

- Treat prompts like code: versioned in the repo (this repo does), reviewed, and changed together with an eval run.
- Keep a **golden set** per recipe with realistic and adversarial cases. Score deterministically where a label exists (accuracy, precision and recall per class), and use LLM-as-judge only for free text.
- Run evals on every prompt or model change and on model upgrades. Compare against the last accepted score, not against 100%.
- Pin model versions in production configuration and upgrade deliberately.
- See `recipes/evals/` for a runnable example.

## 6. Security

Use the **OWASP Top 10 for LLM Applications (2025)** as your checklist. Prompt injection (LLM01) is still #1. Other entries include sensitive information disclosure, improper output handling, excessive agency, system prompt leakage and unbounded consumption.

- **Prompt injection is not solved by prompts.** An LLM guardrail (recipe 03) is one layer. The security boundary is what the model is *allowed to do*: least-privilege tools, allow-lists, no secrets in prompts. [Untrusted content](../recipes/context/untrusted-content) shows the layers for indirect injection (retrieved documents, web pages, emails): pattern tripwires, a screening call, escaped data tags, an answer step without tools and an output guard for links.
- **Treat model output as untrusted input.** Validate it against the schema (done here), escape it before rendering HTML, and never pass it unchecked to SQL, shells or URLs.
- **Human approval for side effects** (payments, emails, deletions), especially in agentic flows (excessive agency).
- **Unbounded consumption**: per-user rate limits, request-size limits and spend alerts on the backend (see ADR 0005).
- **Keys** live only server-side, rotated, one key per environment or project.

## 7. Data protection and compliance

- **Data residency differs by provider and channel. Check it per project:**
  - **Anthropic (Claude API)**: `inference_geo` controls where inference runs (per request or as a workspace default). `"us"` costs 1.1× standard pricing, while `"global"` is standard. Workspace geo, which controls where data is stored, can only be set when the workspace is created, and `"us"` is currently the only option. On Amazon Bedrock and Google Cloud, the region comes from the endpoint or inference profile instead. For EU-only processing, these cloud channels are the usual route.
  - **Local models (Ollama)**: data stays on your own hardware, with no external processor and no DPA. You pay with hardware, operations and a quality gap to the frontier models, so check per use case with the evals whether a local model is good enough. Ollama's cloud models (`ollama.com`) are an external service again.
  - **OpenAI**: data residency is configured **per project**. EU residency can only be chosen when creating a new project. Region endpoints (`eu.api.openai.com` etc.) are charged a 10% uplift for eligible models released on or after 5 March 2026. Requests in such projects are handled in-region with zero data retention.
- **Retention and training**: clarify zero data retention (ZDR) eligibility and contractual terms (DPA, sub-processors). By default, OpenAI does not train on API data.
- **Data minimisation**: send only what a step needs. Pseudonymise identifiers before the call where possible.
- In regulated environments (finance, health), document model, provider, region and data flows per use case, the same way as for any other processor.

## Sources

- Anthropic: [Prompt caching](https://platform.claude.com/docs/en/build-with-claude/prompt-caching), [Data residency](https://platform.claude.com/docs/en/manage-claude/data-residency), [Errors](https://docs.claude.com/en/api/errors), [Rate limits](https://docs.anthropic.com/en/api/rate-limits)
- Ollama: [API: chat](https://docs.ollama.com/api/chat), [Structured outputs](https://docs.ollama.com/capabilities/structured-outputs), [Tool calling](https://docs.ollama.com/capabilities/tool-calling)
- OpenAI: [Data residency guide](https://developers.openai.com/api/docs/guides/data-residency), [Data residency in Europe](https://openai.com/index/introducing-data-residency-in-europe/)
- OpenTelemetry: [GenAI semantic conventions](https://opentelemetry.io/docs/specs/semconv/gen-ai/), [semantic-conventions-genai](https://github.com/open-telemetry/semantic-conventions-genai)
- OWASP: [Top 10 for LLM Applications](https://genai.owasp.org/llm-top-10/)
- Anthropic: [Building effective agents](https://www.anthropic.com/research/building-effective-agents)
