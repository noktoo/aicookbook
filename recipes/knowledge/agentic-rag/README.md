# Agentic RAG

Classic (semantic) RAG decides **before** the model sees anything: chunk, embed, retrieve the top-k chunks, paste them into the prompt. Agentic RAG hands the search to the model. It gets three read-only tools over the source files, decides what to look at next, follows clues across documents and answers only when it has evidence. This is how coding agents explore a codebase; the recipe applies it to a folder of company notes.

```mermaid
graph LR
    Q[Question] --> A[Agent]
    A -->|"list_files / grep / read_file"| N[notes/]
    N -->|evidence| A
    A -->|submit_answer| V{Citations verified?}
    V -->|no: error to the model| A
    V -->|yes| R[Answer + citations]
```

Ported from [knowledge/agentic-rag](https://github.com/daveebbelaar/ai-cookbook/tree/main/knowledge/agentic-rag) (Pydantic AI, Python only). Here it runs on the cookbook's provider-neutral `chat` API in all four languages, with the production defaults of the original built in. The sample notes are the original's fictional company (see [NOTICE.md](NOTICE.md)).

## When to use which

| | Semantic RAG | Agentic RAG |
|---|---|---|
| Good at | Fuzzy, paraphrased questions over large corpora; one round trip | Exact facts (IDs, times, error codes), questions that need several documents, sources that change often |
| Infrastructure | Embedding model, vector store, ingestion pipeline, re-indexing | The files (or any store you can list, search and read) |
| Cost and latency | One retrieval, one model call | Several model calls per question (bounded by `max_steps`) |
| Failure mode | Right chunk not in the top-k, answer sounds confident anyway | Model searches for the wrong term; visible in the tool log |

They combine well: a semantic `search` can be a fourth tool next to `grep`.

## Assets

`notes/` (8 markdown files), `tools.json` (provider-neutral tool definitions), `prompts/system.md`, `prompts/reminder.md`, `config.json`, `fixtures/cases.json` (agent loop with the mock client), `fixtures/tools.json` (tool cases: `tool`, `arguments`, exact `expect`ed result).

`config.json`: `notes_dir`, `max_steps` (8), `max_pattern_length` (200), `grep_default_results` (30), `grep_max_results` (50), `grep_max_context` (5), `read_max_lines` (200).

## Tools

Every tool returns a JSON object. **Errors are results** (`{ "error": "..." }`), never exceptions, so the model can fix a bad regex or a wrong file name itself. Optional parameters are `null` (strict mode requires every property) and then take their default.

Lines: the file is read as UTF-8, `\r\n` becomes `\n`, split on `\n`, a trailing empty element (final newline) is dropped. Files are sorted by ordinal string comparison of their names.

| Tool | Behaviour |
|------|-----------|
| `list_files(pattern)` | Default `*.md`. Glob over file names in the notes folder: only `*` and `?`, case-insensitive, full match. A pattern containing `/`, `\` or `..` → `error: "pattern must be a file name glob without path separators"`. Result `{ "files": [...] }`. |
| `grep(pattern, max_results, context)` | Case-insensitive regex over every `*.md` file, line by line. Checks in this order: empty → `"pattern must not be empty"`; longer than `max_pattern_length` → `"pattern must be at most 200 characters"`; `max_results` (default 30) outside 1..50 → `"max_results must be between 1 and 50"`; `context` (default 0) outside 0..5 → `"context must be between 0 and 5"`; regex does not compile → `"invalid pattern: {pattern}"`. Only the first `max_results` matching lines (in file order) are returned. Each match is `file:line: text`; with `context`, the lines around it are `file-line- text`; a line is emitted once even if windows overlap, and a line that is itself one of the returned matches always uses `:`. `text` is the trimmed line; an empty line has no trailing space (`file-46-`). Result `{ "matches": [...], "truncated": bool }`, `truncated` = more matches existed than returned. |
| `read_file(path, offset, limit)` | Path check first (below). `offset` (default 1) < 1 → `"offset must be 1 or greater"`; `limit` (default 200) outside 1..200 → `"limit must be between 1 and 200"`; `offset` beyond the last line → `"offset {offset} is past the end of {path} ({n} lines)"`. Result `{ "path", "total_lines", "start", "end", "content" }` with `content` = lines `"{n}: {line}"` joined by `\n` (untrimmed); `end` is clamped to the last line. |
| `submit_answer(answer, citations)` | The structured final answer. Every citation `{ file, line, quote }` is verified (below). All verified (or no citations) → `{ "accepted": true }` and the loop ends. Otherwise `{ "error": "some citations could not be verified; fix or drop them", "unverified": [{ "index", "file", "line", "reason" }] }` and the loop continues. |

Unknown tool → `{ "error": "unknown tool: {name}" }`.

**Path sandbox.** Resolve `path` against the notes folder (an absolute path wins, as in every language's path API; follow symlinks where the file exists). The result's parent must be exactly the notes folder, otherwise `"path is outside the notes directory: {path}"`; an empty path is outside too. A path that passes but is not an existing file → `"file not found: {path}"`.

**Citation check.** Reasons, in this order: file fails the path check or does not exist → `"unknown file"`; quote empty after normalising → `"empty quote"`; `line` outside 1..n → `"line out of range"`; otherwise take as many lines from `line` on as the trimmed quote has lines, join them with a space, normalise, and the normalised quote must be a substring → else `"quote not found at that line"`. Normalise = remove `*` and `` ` ``, collapse whitespace runs to one space, trim. Case-sensitive.

## Agent loop

Input `{ "question": "string" }`.

| Step | What |
|------|------|
| 1 | `chat(system, messages, tools)` with the four tools |
| 2 | No tool calls (the model answered in prose): append the assistant text (`"(no answer)"` if empty) and a user message with `prompts/reminder.md`, go to 1 |
| 3 | Otherwise append the assistant message with the calls, execute each call in order, append one `tool` message per result (JSON). If a `submit_answer` call in this turn was accepted (the first one counts), stop: `answered` |
| 4 | After `max_steps` chat calls without an accepted answer: `max_steps_reached` |

Result:
`{ "status": "answered | max_steps_reached", "answer": "string | null", "citations": [{ "file", "line", "quote" }], "grounded": bool, "steps": 3, "tool_calls": [{ "name", "arguments", "result" }] }`
`grounded` = answered with at least one (verified) citation. An answer with an empty citation list means "the notes don't say"; callers decide how to show that. `steps` = number of `chat` calls. On `max_steps_reached`: `answer` null, `citations` empty, `grounded` false.

## Production notes

- **The interface is the pattern, not the storage.** Keep the three actions (list, search, read) and swap the backend: a mounted read-only folder, PostgreSQL (`ILIKE` or full-text search with a GIN index), or an object store with a small search index in front. For PDF, DOCX or HTML, extract text first and cite the original file.
- **Bound every tool output and the loop.** Count caps (`max_results`, `read_max_lines`), a pattern length cap and `max_steps`. The original adds a wall-clock timeout per search; do that too if the corpus is large.
- **Regex is untrusted input.** A model-written pattern can backtrack catastrophically (ReDoS). In production use a linear-time engine (ripgrep or RE2) behind the same interface, or a match timeout (.NET `Regex` has one). At scale, call `rg` as a process with a fixed argument list and `--no-config`, never through a shell.
- **Sandbox the filesystem.** The model supplies the path; code decides. Resolve, then check containment. Mount the notes read-only.
- **Verify citations in code.** A citation the model invented fails the check and goes back to the model as an error. That is cheap, deterministic and catches most "confident but unsupported" answers. It proves the quote exists, not that it supports the claim; for that add an evaluator ([05 · Evaluator-optimizer](../../workflows/05-evaluator-optimizer)).
- **Sort for recency when the corpus changes.** The original sorts search results by modification time (`rg --sortr=modified`), as coding agents do. The recipe sorts by name so the fixtures are deterministic.
- **Log every step.** The tool log is your debugger: when an answer is wrong you can see which search was missing.
- **Notes are untrusted text.** Whatever is in a file enters the prompt (indirect prompt injection). Read-only tools limit the damage.
