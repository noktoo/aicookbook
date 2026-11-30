# 0006: Link official cookbooks instead of copying them

- Status: Accepted
- Date: 2026-11-30

## Context

Anthropic, OpenAI, Spring, Microsoft, Vercel, Google/Angular and JetBrains publish official examples, several of them for the same patterns as this repo. Copying them (vendoring, submodules) would keep them close by, but they change often and come with their own licences and toolchains.

## Decision

We **link** to official sources from `docs/official-cookbooks.md` and from a "See also" section in every recipe. Links point to stable entry points (repo, folder, docs page) and are checked weekly. A quarterly review looks for new or moved sources.

## Alternatives considered

- **Git submodules**: pinned and offline-available, but they go stale silently, need extra tooling and bring large repos.
- **Copying examples into the repo**: licence mixing and drift. They would also have to be adapted to this repo's conventions.
- **No references**: readers would miss the framework-based equivalents.

## Consequences

- No third-party code in the repo and nothing extra in CI.
- Links can break. The weekly link check opens an issue, and the quarterly review fixes it.
