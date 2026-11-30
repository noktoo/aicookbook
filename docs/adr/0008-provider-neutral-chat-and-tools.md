# 0008: Provider-neutral chat and tool format

- Status: Accepted
- Date: 2026-11-30

## Context

The building blocks need more than one structured call: conversation history (memory), plain text answers, and tool use, where the model requests a function call and code returns the result. Anthropic and OpenAI model this differently:

- Anthropic: `tool_use` and `tool_result` **content blocks** inside alternating user/assistant messages. Several tool results go into **one** user message.
- OpenAI Responses API: separate **input items** `function_call` (arguments as a JSON string) and `function_call_output`, matched by `call_id`.

Exposing either format to the recipes would tie every recipe, fixture and test to one provider.

## Decision

`LlmClient.chat(system, messages, tools?) -> Turn` uses one small neutral format (see the porting guide): `user`/`assistant` text messages, assistant messages with `tool_calls[{id, name, arguments}]`, and `tool` messages with `tool_call_id` and string content. Tool definitions are `{name, description, input_schema}` and live in the recipe folder (`tools.json`). The adapters translate in both directions. They are covered by offline wire tests against a local fake server (Python and TypeScript). Tools are executed by **recipe code**, never by the adapter.

## Alternatives considered

- **Use one provider's format and convert for the other**: the "native" side would look simpler, but the other side would be full of special cases, and fixtures would be provider-shaped.
- **SDK tool runners and agent loops** (e.g. tool-runner helpers in the SDKs): convenient, but they hide the loop, which is exactly what block 03 is meant to show. They also differ per language.
- **A framework abstraction** (ADR 0002): rejected for the same reasons as before.

## Consequences

- Recipes and fixtures stay provider-agnostic. Switching providers needs no change in recipe code.
- Provider-specific features (parallel tool-call settings, server tools, caching on individual blocks) are not exposed. Add them to the adapters deliberately when a recipe needs them.
- The neutral format is deliberately small: no images, no streaming. Those are extensions for later recipes.
