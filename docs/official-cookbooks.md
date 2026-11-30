# Official cookbooks and samples

This cookbook teaches the patterns with **official SDKs and plain code**. The sources below are the official example collections per language. Use them when you want the same pattern on top of a framework (Spring AI, Microsoft Agent Framework, AI SDK, Genkit …), or for topics this repo doesn't cover.

We **link** to these sources instead of copying them, so they stay current, keep their own licences and don't bloat CI. A weekly link check (`.github/workflows/links.yml`) reports dead links as an issue. The quarterly review checks whether new official sources should be added.

Last checked: **2026-11-30**

## Pattern references (same patterns as `recipes/workflows`)

These implement the same set of patterns from Anthropic's [Building Effective Agents](https://www.anthropic.com/research/building-effective-agents): chaining, routing, parallelization, orchestrator–workers and evaluator–optimizer.

| Language | Source | Maintainer | Approach |
|----------|--------|------------|----------|
| Python | [claude-cookbooks · patterns/agents](https://github.com/anthropics/claude-cookbooks/tree/main/patterns/agents) | Anthropic | Plain SDK, notebooks. The reference implementation of the article. |
| Java | [spring-ai-examples · agentic-patterns](https://github.com/spring-projects/spring-ai-examples/tree/main/agentic-patterns), [docs](https://docs.spring.io/spring-ai/reference/api/effective-agents.html) | Spring team | Spring AI `ChatClient`, one Maven module per pattern |
| TypeScript | [AI SDK · Workflow patterns](https://ai-sdk.dev/docs/agents/workflows) | Vercel | AI SDK (`generateText`, structured output) |
| TypeScript | [Cloudflare · Agentic patterns](https://developers.cloudflare.com/agents/concepts/agentic-patterns/) | Cloudflare | AI SDK running in Durable Objects |
| C# | [Microsoft Agent Framework](https://github.com/microsoft/agent-framework) ([docs](https://learn.microsoft.com/agent-framework/)) | Microsoft | Graph-based workflows with executors and edges, .NET and Python |

## By language

### Python
- [anthropics/claude-cookbooks](https://github.com/anthropics/claude-cookbooks): Anthropic's notebooks for tool use, RAG, agents, multimodal and more.
- [OpenAI Cookbook](https://developers.openai.com/cookbook): OpenAI's examples and guides (mostly Python, some TypeScript).

### TypeScript / Node
- [AI SDK Cookbook](https://ai-sdk.dev/cookbook): Vercel's recipes for Node, Next.js and API servers. Provider-agnostic.
- [Cloudflare Agents](https://developers.cloudflare.com/agents/): agent patterns and hosting on Workers.

### Angular
- [angular.dev/ai](https://angular.dev/ai): the Angular team's AI guide.
- [angular/examples](https://github.com/angular/examples): the official example apps, including
  - [genkit-angular-starter-kit](https://github.com/angular/examples/tree/main/genkit-angular-starter-kit) (agentic workflow, recommended starting point)
  - [firebase-ai-logic-angular-example](https://github.com/angular/examples/tree/main/firebase-ai-logic-angular-example) (chat agent with tool calling)
  - [genkit-angular-story-generator](https://github.com/angular/examples/tree/main/genkit-angular-story-generator), [dynamic-sdui-app](https://github.com/angular/examples/tree/main/dynamic-sdui-app)
- [AI SDK · Angular](https://ai-sdk.dev/docs/getting-started/angular): `@ai-sdk/angular` bindings (Vercel, provider-agnostic).
- Angular CLI MCP server (`find_examples`, AI tutor): see [Develop with AI](https://angular.dev/ai/develop-with-ai).

Note: the Angular examples focus on Google products (Gemini, Genkit, Firebase), but Genkit itself is model-agnostic. Firebase AI Logic calls the model **from the browser** through Firebase's own security layer. Our client deliberately goes through a backend instead (see `docs/porting-guide.md`).

### C# / .NET
- [dotnet/ai-samples](https://github.com/dotnet/ai-samples): Microsoft's official .NET AI samples, built on `Microsoft.Extensions.AI` (swap providers without changing app code).
- [microsoft/agent-framework](https://github.com/microsoft/agent-framework): Microsoft Agent Framework samples, from getting started through workflows, hosting and end-to-end apps.

### Java
- [spring-projects/spring-ai-examples](https://github.com/spring-projects/spring-ai-examples): the Spring team's examples (agentic patterns, MCP, RAG …).
- [langchain4j/langchain4j-examples](https://github.com/langchain4j/langchain4j-examples): LangChain4j examples, including the [agentic-tutorial](https://github.com/langchain4j/langchain4j-examples/tree/main/agentic-tutorial).

### Kotlin
- [JetBrains/koog · examples](https://github.com/JetBrains/koog/tree/main/examples): JetBrains' agent framework (Kotlin DSL, also a Java API).
- [spring-ai-examples · kotlin](https://github.com/spring-projects/spring-ai-examples/tree/main/kotlin): Spring AI with Kotlin.

## When to use what

| You want … | Use |
|------------|-----|
| to understand a pattern with minimal magic, identical in every language | this repo |
| the same pattern in an existing Spring / .NET / Next.js stack | the framework references above |
| a specific provider feature (caching, batch, files, realtime …) | the provider cookbook (Anthropic, OpenAI) |
| Angular UI patterns for AI (streaming, generative UI) | angular/examples, `@ai-sdk/angular` |
