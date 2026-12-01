// Run a recipe against a real provider.
//   npm run cookbook -- 01-prompt-chaining
//   npm run cookbook -- 02-routing '{"user_input": "Move my 1:1 to Friday"}'
//   LLM_PROVIDER=openai npm run cookbook -- 03-parallelization
//   npm run cookbook -- eval-routing-accuracy                 # runs the golden set
import { Recipe, type Json } from "./assets.js";
import { createClient } from "./llm.js";
import { UsageMeter, addListener } from "./telemetry.js";
import { WORKFLOWS, recipePath, runWorkflow } from "./workflows/index.js";

const [id, rawInput] = process.argv.slice(2);
if (!id || !(id in WORKFLOWS)) {
  console.error(`usage: cookbook <${Object.keys(WORKFLOWS).join("|")}> [input-json]`);
  process.exit(1);
}
let input: Json;
if (rawInput) {
  input = JSON.parse(rawInput) as Json;
} else if (id.startsWith("eval-")) {
  input = {}; // evals default to their golden set
} else {
  const { today: _today, ...example } = new Recipe(recipePath(id)).cases()[0]!.input; // live runs use the real date
  input = example;
}
const meter = new UsageMeter();
addListener(meter.listener);
console.log(JSON.stringify(await runWorkflow(id, createClient(), input), null, 2));
// Usage and estimated cost on stderr, so stdout stays pure JSON
console.error(JSON.stringify({ usage: meter.summary() }, null, 2));
