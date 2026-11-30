# 0004: Mock-based fixture tests, live calls only in a scheduled smoke test

- Status: Accepted
- Date: 2026-11-30

## Context

LLM calls are slow, cost money, need secrets and are not deterministic. Tests against real models are flaky, and CI on pull requests (including Dependabot) should not need API keys.

## Decision

Each recipe's `fixtures/cases.json` holds inputs, **canned model responses per schema name** and the expected result (subset match). Every language runs all cases against a `MockClient` in CI. What these tests check is the **control flow** (gates, routing, aggregation, data passing), not model quality. Real provider calls run only in the monthly `live-smoke` workflow and in evals (ADR 0007).

## Alternatives considered

- **Live calls in CI**: realistic, but slow, costly, flaky and needs secrets on every PR.
- **Recorded HTTP cassettes (VCR)**: realistic payloads, but tied to one SDK version and wire format per language, so four recording setups.
- **No tests for recipe logic**: unacceptable for a reference repo.

## Consequences

- CI runs fast and deterministically without secrets, and the same cases prove all four ports behave the same.
- A wrong prompt is not caught by these tests. That is the job of evals and the smoke test.
- Adapter wire format is covered separately by offline request tests against a local fake server (Python and TypeScript).
