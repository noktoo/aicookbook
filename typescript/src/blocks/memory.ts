// Building block 02 · Memory: the application passes the conversation. Spec: recipes/building-blocks/02-memory
import { Recipe } from "../assets.js";
import type { LlmClient, Message } from "../llm.js";

const recipe = new Recipe("building-blocks/02-memory");

export interface MemoryInput {
  history?: Message[];
  message: string;
}

export async function run(llm: LlmClient, input: MemoryInput): Promise<{ answer: string | null; history: Message[] }> {
  // The model is stateless: everything it should "remember" is sent again with this call
  const messages: Message[] = [...(input.history ?? []), { role: "user", content: input.message }];
  const turn = await llm.chat(recipe.prompt("system"), messages);
  // Return the updated history; the caller stores it (session, database, cache)
  return { answer: turn.text, history: [...messages, { role: "assistant", content: turn.text ?? "" }] };
}
