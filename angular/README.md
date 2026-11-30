# Angular client

A small UI for the cookbook HTTP contract (`GET /api/recipes`, `POST /api/recipes/{id}/run`). It never calls an LLM provider directly, because API keys must not reach the browser.

```bash
# terminal 1: backend (TypeScript server)
cd ../typescript && npm run serve

# terminal 2: UI on http://localhost:4200, /api is proxied to :3000 (proxy.conf.json)
npm start
```

Tests: `npx ng test --watch=false` (the HTTP calls are mocked with `HttpTestingController`).

## Official Angular AI examples

This client is deliberately minimal and provider-neutral. For richer Angular patterns (streaming chat, generative UI, tool calling), see the Angular team's examples:

- [angular.dev/ai](https://angular.dev/ai) and [angular/examples](https://github.com/angular/examples), e.g. the [Genkit starter kit](https://github.com/angular/examples/tree/main/genkit-angular-starter-kit)
- [`@ai-sdk/angular`](https://ai-sdk.dev/docs/getting-started/angular): `Chat` and structured-output helpers for Angular (Vercel AI SDK)

The full list is in [docs/official-cookbooks.md](../docs/official-cookbooks.md).
