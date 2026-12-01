# Kotlin

Kotlin examples on top of the [Java implementation](../java). Kotlin runs on the JVM and calls Java directly, so there is no fifth port of every recipe: the Java clients, providers and recipes are used as they are, and this module shows what Kotlin adds on top.

| File | What it shows |
|------|---------------|
| [LlmExtensions.kt](src/main/kotlin/cookbook/kotlin/LlmExtensions.kt) | `llm.ask<T>(…)` with a reified type instead of `Class<T>`, and `streamTextFlow(…)`: the callback-based `streamText` as a cold `Flow<String>` (cancelling the collector ends the provider stream) |
| [Routing.kt](src/main/kotlin/cookbook/kotlin/Routing.kt) | [02 · Routing](../recipes/workflows/02-routing) written in idiomatic Kotlin: `@JvmRecord data class` for the schemas, a `sealed interface` for the route so `when` must handle every case |
| [Main.kt](src/main/kotlin/cookbook/kotlin/Main.kt) | A small CLI: the Kotlin routing, streaming, or any Java recipe by id |

The tests run the Kotlin routing against the **same shared fixtures** as every other language, and the Flow against the [08 · Streaming](../recipes/building-blocks/08-streaming) fixture.

```bash
mvn -f ../java install -DskipTests     # the Java cookbook as a local dependency
mvn verify
mvn -q exec:java -Dexec.args="routing 'Move the team meeting to Friday 3pm'"
mvn -q exec:java -Dexec.args="stream 'Explain streaming in two sentences'"
mvn -q exec:java -Dexec.args="recipe kb-agentic-rag"
```

Provider configuration is the same as everywhere else (`LLM_PROVIDER`, `LLM_MODEL`, API keys, `OLLAMA_HOST`).

## Notes

- `@JvmRecord` makes the data classes Java records, so the cookbook's snake_case Jackson mapper builds them without the Jackson Kotlin module.
- The Java client is blocking. `streamTextFlow` moves the call to `Dispatchers.IO`; for a fully non-blocking stack use the providers' async clients or a framework with coroutine support.
- For a Kotlin-native agent framework (graph workflows, tools, persistence, OpenTelemetry, multiplatform) see [Koog](https://github.com/JetBrains/koog) by JetBrains. This repo stays framework-free on purpose ([ADR 0002](../docs/adr/0002-official-sdks-over-frameworks.md)).
