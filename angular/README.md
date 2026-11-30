# Angular client

A small UI for the cookbook HTTP contract (`GET /api/recipes`, `POST /api/recipes/{id}/run`). It never calls an LLM provider directly, because API keys must not reach the browser.

```bash
# terminal 1: backend (TypeScript server)
cd ../typescript && npm run serve

# terminal 2: UI on http://localhost:4200, /api is proxied to :3000 (proxy.conf.json)
npm start
```

Tests: `npx ng test --watch=false` (the HTTP calls are mocked with `HttpTestingController`).
