// Shared agent runtime: knowledge-base and billing tools, policy hooks, budgets and a bounded agent loop.
// Spec: recipes/agents/harness and recipes/agents/multi-agent
import { resolve } from "node:path";
import { Recipe, type Json } from "../assets.js";
import { NotesTools, type Config as RagConfig } from "../knowledge/agenticRag.js";
import type { LlmClient, Message, ToolDefinition } from "../llm.js";

const shared = new Recipe("agents");

export type Decision = "executed" | "blocked" | "pending_approval";
export type Execute = (name: string, args: Json) => [Json, Decision];
/** The loop also accepts an asynchronous executor (delegation runs a whole subagent). */
export type LoopExecute = (name: string, args: Json) => [Json, Decision] | Promise<[Json, Decision]>;
export interface LoggedCall {
  name: string;
  arguments: Json;
  result: Json;
  decision: Decision;
}

interface Transaction {
  transaction_id: string;
  customer_id: string;
  date: string;
  amount: number;
  status: string;
  duplicate_of: string | null;
  payment_method: string;
}

export interface RuntimeConfig {
  knowledge_dir: string;
  max_tool_calls: number;
  max_tool_result_chars: number;
  auto_refund_limit: number;
}

/** The fake payment gateway, with the refund rules enforced in code (a pre-tool hook), not in the prompt. */
export class Billing {
  private readonly transactions = shared.json<{ transactions: Transaction[] }>("billing.json").transactions;
  private readonly verified = new Map<string, Transaction>();
  readonly refunds: { refund_id: string; transaction_id: string; amount: number }[] = [];
  readonly pending: { transaction_id: string; amount: number; reason: string }[] = [];

  constructor(private readonly limit: number) {}

  check(args: Json): [Json, Decision] {
    const found = this.transactions.filter(
      (t) => t.customer_id === args.customer_id && t.date === args.transaction_date,
    );
    if (!found.length)
      return [{ error: `no transactions for ${args.customer_id} on ${args.transaction_date}` }, "executed"];
    for (const t of found) this.verified.set(t.transaction_id, t);
    return [
      {
        transactions: found.map((t) => ({
          transaction_id: t.transaction_id,
          amount: t.amount,
          status: t.status,
          duplicate_of: t.duplicate_of,
          refund_eligible: t.duplicate_of !== null,
          payment_method: t.payment_method,
        })),
      },
      "executed",
    ];
  }

  refund(args: Json): [Json, Decision] {
    const tid = String(args.transaction_id ?? "");
    const txn = this.verified.get(tid);
    if (!txn) return [{ error: `verify transaction ${tid} with check_payment_gateway first` }, "blocked"];
    if (txn.customer_id !== args.customer_id)
      return [{ error: `transaction ${tid} does not belong to ${args.customer_id}` }, "blocked"];
    if (txn.duplicate_of === null)
      return [{ error: `transaction ${tid} is not refund-eligible (not a duplicate)` }, "blocked"];
    if ([...this.refunds, ...this.pending].some((r) => r.transaction_id === tid)) {
      return [{ error: `transaction ${tid} was already refunded or is pending approval` }, "blocked"];
    }
    if (Math.abs(Number(args.amount ?? 0) - txn.amount) > 0.005) {
      return [{ error: `amount must equal the transaction amount (${txn.amount.toFixed(2)})` }, "blocked"];
    }
    if (txn.amount > this.limit) {
      this.pending.push({ transaction_id: tid, amount: txn.amount, reason: String(args.reason ?? "") });
      return [
        { status: "pending_approval", transaction_id: tid, reason: `refunds over $${this.limit} need L2 approval` },
        "pending_approval",
      ];
    }
    const refund = {
      refund_id: `ref_${String(this.refunds.length + 1).padStart(3, "0")}`,
      transaction_id: tid,
      amount: txn.amount,
    };
    this.refunds.push(refund);
    return [{ ...refund, status: "processed", eta: "3-5 business days" }, "executed"];
  }
}

/** Everything an agent can do in one case, with a tool-call budget shared by all agents of the case. */
export class Runtime {
  readonly notes: NotesTools;
  readonly billing: Billing;
  readonly definitions: Map<string, ToolDefinition>;
  private toolCalls = 0;

  constructor(
    private readonly config: RuntimeConfig,
    recipeRoot: string,
  ) {
    const rag = new Recipe("knowledge/agentic-rag");
    this.notes = new NotesTools(resolve(recipeRoot, config.knowledge_dir), rag.config<RagConfig>());
    this.billing = new Billing(config.auto_refund_limit);
    const all = [...rag.json<ToolDefinition[]>("tools.json"), ...shared.json<ToolDefinition[]>("tools.json")];
    this.definitions = new Map(all.map((d) => [d.name, d]));
  }

  tools(names: string[]): ToolDefinition[] {
    return names.map((n) => this.definitions.get(n)!);
  }

  readonly execute: Execute = (name, args) => {
    if (this.toolCalls >= this.config.max_tool_calls) {
      return [{ error: `tool call budget of ${this.config.max_tool_calls} exhausted; finish now` }, "blocked"];
    }
    this.toolCalls++;
    let outcome: [Json, Decision];
    if (name === "check_payment_gateway") outcome = this.billing.check(args);
    else if (name === "issue_refund") outcome = this.billing.refund(args);
    else if (["list_files", "grep", "read_file"].includes(name)) outcome = [this.notes.execute(name, args), "executed"];
    else return [{ error: `unknown tool: ${name}` }, "blocked"];
    const size = JSON.stringify(outcome[0]).length;
    if (size > this.config.max_tool_result_chars) {
      return [{ error: `result too large (${size} characters); narrow the request` }, "blocked"];
    }
    return outcome;
  };

  /** Do not trust the model's claim: a reported refund id must have been issued in this case. */
  readonly checkRefundId = (report: Json): string[] => {
    const rid = report.refund_id;
    if (rid === null || rid === undefined) return [];
    return this.billing.refunds.some((r) => r.refund_id === rid)
      ? []
      : [`refund_id ${String(rid)} was not issued in this case`];
  };
}

export interface LoopOutcome {
  status: "finished" | "answered" | "max_steps_reached";
  final: Json | string | null;
  steps: number;
  tool_calls: LoggedCall[];
}

/** A bounded agent loop. With `finish`, only an accepted call of that tool ends it; without, a text answer does. */
export async function runLoop(
  llm: LlmClient,
  system: string,
  task: string,
  tools: ToolDefinition[],
  execute: LoopExecute,
  maxSteps: number,
  finish?: string,
  validate?: (args: Json) => string[],
  reminder?: string,
): Promise<LoopOutcome> {
  const messages: Message[] = [{ role: "user", content: task }];
  const calls: LoggedCall[] = [];
  const allowed = new Set(tools.map((t) => t.name));
  for (let step = 1; step <= maxSteps; step++) {
    const turn = await llm.chat(system, messages, tools);
    if (!turn.tool_calls.length) {
      if (finish === undefined) return { status: "answered", final: turn.text, steps: step, tool_calls: calls };
      messages.push({ role: "assistant", content: turn.text || "(no answer)" });
      messages.push({ role: "user", content: reminder ?? `Finish with ${finish}.` });
      continue;
    }
    messages.push({ role: "assistant", content: turn.text, tool_calls: turn.tool_calls });
    let final: Json | null = null;
    for (const call of turn.tool_calls) {
      let result: Json;
      let decision: Decision;
      if (!allowed.has(call.name)) {
        // Least privilege in code: the definitions alone don't stop a call
        [result, decision] = [{ error: `tool ${call.name} is not available to this agent` }, "blocked"];
      } else if (call.name === finish) {
        const problems = validate ? validate(call.arguments) : [];
        [result, decision] = problems.length
          ? [{ error: problems.join("; ") }, "blocked"]
          : [{ accepted: true }, "executed"];
        if (!problems.length && final === null) final = call.arguments;
      } else {
        [result, decision] = await execute(call.name, call.arguments);
      }
      console.info(
        `step ${step}: ${call.name}(${JSON.stringify(call.arguments)}) -> ${JSON.stringify(result)} [${decision}]`,
      );
      calls.push({ name: call.name, arguments: call.arguments, result, decision });
      messages.push({ role: "tool", tool_call_id: call.id, content: JSON.stringify(result) });
    }
    if (final !== null) return { status: "finished", final, steps: step, tool_calls: calls };
  }
  return { status: "max_steps_reached", final: null, steps: maxSteps, tool_calls: calls };
}
