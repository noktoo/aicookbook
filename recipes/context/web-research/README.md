# Web research: internal knowledge plus the web

Most real agents need more than one source: an internal knowledge base for the rules, and the web for what changed since. This recipe combines a handbook search, a web search and a page fetch in one agent, and keeps two things under control in code: **where the agent may go** (a domain allowlist, https only, no redirects) and **what it may claim** (every citation is checked against the handbook section or a page it actually fetched).

```mermaid
graph LR
    Q[Question] --> A[Agent]
    A -->|search_handbook| H[Handbook sections, BM25]
    A -->|web_search| S[Search backend]
    S -->|results on allowed domains only| A
    A -->|fetch_page| G{https and allowed domain?}
    G -->|yes| P[Page as text]
    G -->|no| E[Error to the model]
    A -->|submit_answer| V{Quotes in section / fetched page?}
    V -->|no| A
    V -->|yes| R[Answer + citations]
```

Ported from [context/web](https://github.com/daveebbelaar/ai-cookbook/tree/main/context/web) (OpenAI Responses API with its built-in `web_search` tool and domain filters, Docling for pages, a handbook returned in full). Here the search backend is pluggable and the same in four languages, the handbook is searched by section (the [hybrid-retrieval](../../knowledge/hybrid-retrieval) chunker and BM25), and the loop is the [agent runtime's](../../agents) bounded loop with a finish tool.

## Assets

`handbook.md` (from the original; see [NOTICE.md](NOTICE.md)), `web/pages.json` (a fictional snapshot of four pages on `.example` domains for the offline backend), `tools.json`, `prompts/system.md`, `prompts/reminder.md`, `config.json`, `fixtures/cases.json`, `fixtures/tools.json` (exact tool results, including `html_to_text`).

`config.json`: `max_steps` (8), `allowed_domains` (`["gov.example"]`, overridable with `WEB_ALLOWED_DOMAINS=a.example,b.example`), `handbook_results` (3), `search_results` (5), `max_page_chars` (6000), `fetch_timeout_seconds`, `max_fetch_bytes`.

## Backends

`WEB_BACKEND=offline` (default): `web/pages.json`. Search = BM25 (hybrid-retrieval's tokeniser, stopwords and parameters) over the page texts, ranked by score then URL, score > 0 only; snippet = the first 200 characters of the page text. Fetch returns the stored HTML, or "page not found".

`WEB_BACKEND=live`: fetch via HTTP GET (timeout, byte cap, **redirects not followed** because they could leave the allowlist; a 404 is "page not found"); search via the [Brave Search API](https://api-dashboard.search.brave.com/app/documentation/web-search) (`GET https://api.search.brave.com/res/v1/web/search?q=…&count=…`, header `X-Subscription-Token: $BRAVE_API_KEY`, results from `web.results[]` as `{ title, url, snippet = description as text }`). Set `WEB_ALLOWED_DOMAINS` to the real domains you trust.

## Tools

- **`search_handbook(query)`**: the handbook is chunked by heading (hybrid-retrieval rules, file name `handbook.md`); BM25 over the chunk texts; top `handbook_results` with score > 0 as `{ "sections": [{ "id", "title", "text" (body) }] }`. Returned ids are recorded as used sources.
- **`web_search(query)`**: backend search with `count = search_results`; results whose URL fails the URL check are dropped. `{ "results": [{ "title", "url", "snippet" }], "filtered": n }`. A backend failure is `{ "error": "web search failed: …" }`.
- **`fetch_page(url)`**: URL check, then fetch, then `html_to_text`; `{ "url", "title" (text of `<title>`, else ""), "text" (first `max_page_chars` characters), "truncated" }`. The shown text is remembered per URL for the citation check.

**URL check** (in this order): the URL must start with `https://` (case-insensitive) → else `only https URLs are allowed`; parse it and take the lowercased host (userinfo such as `allowed.example@evil.test` gives host `evil.test`) → parse error or empty host: `invalid url: {url}`; the host must equal an allowed domain or end with `.` + one → else `domain not allowed: {host}`.

**`html_to_text`**: remove `<script>`/`<style>` elements with their content and `<!-- comments -->` (each replaced by a space); replace `<br>`, `<br/>` and closing tags of `p div h1-h6 li tr title article section main nav header footer ul ol table` by a line break (case-insensitive); remove all other tags (no replacement, so inline tags don't add spaces); decode `&nbsp; &lt; &gt; &quot; &#39;` and then `&amp;`; per line, collapse runs of space, tab, CR, FF, VT to one space and trim; drop empty lines; join with `\n`.

Tool results with an `error` are logged with decision `blocked`.

**`submit_answer { answer, citations: [{ source: handbook | web, ref, quote }] }`**: checked per citation, problems reported as `citation {i}: …` and joined with `; `: empty quote (after normalising) → `empty quote`; handbook: unknown id → `unknown handbook section {ref}`, quote not in the section's text → `quote not found in section {ref}`; web: URL not fetched in this run → `page {ref} was not fetched in this run`, quote not in the fetched text → `quote not found on page {ref}`. Normalise = remove `*` and `` ` ``, collapse whitespace, trim; substring match.

Input `{ "question": "string" }` → result
`{ "status": "finished | max_steps_reached", "answer", "citations", "grounded" (at least one citation), "steps", "sources": { "handbook": [section ids returned], "web": [urls fetched] }, "tool_calls": [{ "name", "arguments", "result", "decision" }] }`

## Production notes

- **Egress control is a security boundary.** An agent that can fetch any URL can be steered (prompt injection in a page) into calling internal services (SSRF) or leaking data in a query string. Allowlist domains, require https, don't follow redirects blindly, and in production also block private and link-local IP ranges after DNS resolution and run fetches from an isolated network.
- **Web content is untrusted input.** Treat page text as data: it enters the prompt, so it can carry instructions. Keep side-effecting tools away from agents that read the open web, or require approval.
- **Provider-native web search** (OpenAI's `web_search` tool, Anthropic's web search tool) is simpler when you use one provider: it includes ranking, fetching and citations and supports domain filters. The cost is portability and less control over what is fetched.
- **Cite what was read.** Checking quotes against fetched text turns "the model says it saw it" into "the system saw it". Store the fetched text with the answer for audit.
- **Prefer internal sources for rules.** The handbook is the authority; the web supplies recent changes. When they disagree, show both and let a person decide.
- **Cache and respect sites.** Cache fetches, send an honest User-Agent, keep request rates low, and check the site's terms.
