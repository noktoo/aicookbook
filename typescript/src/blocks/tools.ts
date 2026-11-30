// Building block 03 · Tools: the model asks, code executes, in a bounded loop. Spec: recipes/building-blocks/03-tools
import { Recipe, type Json } from "../assets.js";
import type { LlmClient, Message, ToolDefinition } from "../llm.js";

const recipe = new Recipe("building-blocks/03-tools");

/** A read-only lookup in local data: deterministic, testable, no network. */
export function getOrderStatus(args: { order_id: string }): Json {
  const orders = recipe.json<Json[]>("data/orders.json");
  return orders.find((o) => o.order_id === args.order_id) ?? { error: `order not found: ${args.order_id}` };
}

const TOOLS: Record<string, (args: never) => Json> = { get_order_status: getOrderStatus };

// Errors are returned as tool results, so the model can react to them
function execute(name: string, args: Json): Json {
  const tool = TOOLS[name] as ((args: Json) => Json) | undefined;
  return tool ? tool(args) : { error: `unknown tool: ${name}` };
}

export interface ToolsResult {
  status: "answered" | "max_steps_reached";
  answer: string | null;
  steps: number;
  tool_calls: { name: string; arguments: Json; result: Json }[];
}

export async function run(llm: LlmClient, input: { question: string }): Promise<ToolsResult> {
  const system = recipe.prompt("system");
  const tools = recipe.json<ToolDefinition[]>("tools.json");
  const maxSteps = recipe.config<{ max_steps: number }>().max_steps;
  const messages: Message[] = [{ role: "user", content: input.question }];
  const executed: ToolsResult["tool_calls"] = [];

  for (let step = 1; step <= maxSteps; step++) {
    const turn = await llm.chat(system, messages, tools);
    if (!turn.tool_calls.length) return { status: "answered", answer: turn.text, steps: step, tool_calls: executed };

    messages.push({ role: "assistant", content: turn.text, tool_calls: turn.tool_calls });
    for (const call of turn.tool_calls) {
      const result = execute(call.name, call.arguments);
      console.info(`tool ${call.name}(${JSON.stringify(call.arguments)}) -> ${JSON.stringify(result)}`);
      executed.push({ name: call.name, arguments: call.arguments, result });
      messages.push({ role: "tool", tool_call_id: call.id, content: JSON.stringify(result) });
    }
  }

  console.warn("max steps reached");
  return { status: "max_steps_reached", answer: null, steps: maxSteps, tool_calls: executed };
}
