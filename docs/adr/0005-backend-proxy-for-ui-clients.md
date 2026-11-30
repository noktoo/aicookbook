# 0005: UI clients go through a backend

- Status: Accepted
- Date: 2026-11-30

## Context

The Angular client needs to run recipes. Calling provider APIs from the browser would expose API keys and bypass any server-side control (quotas, logging, input limits, authorisation).

## Decision

Browsers never call LLM providers. UI clients use a small HTTP contract (`GET /api/recipes`, `POST /api/recipes/{id}/run`) that any backend can implement. The TypeScript server implements it today.

## Alternatives considered

- **Direct browser calls with the provider key**: leaks the key. Not acceptable.
- **Short-lived, scoped client tokens or a vendor's client-side security layer** (e.g. Firebase AI Logic with App Check): viable for some products, but ties the UI to one vendor and still needs server-side rules for abuse and cost.
- **Backend-for-frontend per UI**: more flexible, but the cookbook needs one contract that every language can serve.

## Consequences

- Keys, quotas, logging and input validation stay on the server.
- Every backend that implements the contract can serve the same UI, so the contract is part of the porting rules.
- The server is a demo: production needs authentication, rate limiting and request-size limits per user (see `docs/best-practices.md`).
