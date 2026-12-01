"""Shared agent runtime: knowledge-base and billing tools, policy hooks, budgets and a bounded agent loop.
Spec: recipes/agents/harness and recipes/agents/multi-agent."""

from __future__ import annotations

import json
import logging
from collections.abc import Callable
from typing import Any

from cookbook.assets import Recipe
from cookbook.knowledge.agentic_rag import NotesTools
from cookbook.llm import LlmClient

logger = logging.getLogger(__name__)
shared = Recipe("agents")

Json = dict[str, Any]
Execute = Callable[[str, Json], tuple[Json, str]]


class Billing:
    """The fake payment gateway, with the refund rules enforced in code (a pre-tool hook), not in the prompt."""

    def __init__(self, auto_refund_limit: int) -> None:
        self.transactions = shared.json("billing.json")["transactions"]
        self.limit = auto_refund_limit
        self.verified: dict[str, Json] = {}
        self.refunds: list[Json] = []
        self.pending: list[Json] = []

    def check(self, args: Json) -> tuple[Json, str]:
        found = [
            t
            for t in self.transactions
            if t["customer_id"] == args.get("customer_id") and t["date"] == args.get("transaction_date")
        ]
        if not found:
            return {"error": f"no transactions for {args.get('customer_id')} on {args.get('transaction_date')}"}, "executed"
        for t in found:
            self.verified[t["transaction_id"]] = t
        return {
            "transactions": [
                {
                    "transaction_id": t["transaction_id"],
                    "amount": t["amount"],
                    "status": t["status"],
                    "duplicate_of": t["duplicate_of"],
                    "refund_eligible": t["duplicate_of"] is not None,
                    "payment_method": t["payment_method"],
                }
                for t in found
            ]
        }, "executed"

    def refund(self, args: Json) -> tuple[Json, str]:
        tid = args.get("transaction_id", "")
        txn = self.verified.get(tid)
        if txn is None:
            return {"error": f"verify transaction {tid} with check_payment_gateway first"}, "blocked"
        if txn["customer_id"] != args.get("customer_id"):
            return {"error": f"transaction {tid} does not belong to {args.get('customer_id')}"}, "blocked"
        if txn["duplicate_of"] is None:
            return {"error": f"transaction {tid} is not refund-eligible (not a duplicate)"}, "blocked"
        if any(r["transaction_id"] == tid for r in self.refunds + self.pending):
            return {"error": f"transaction {tid} was already refunded or is pending approval"}, "blocked"
        if abs(float(args.get("amount", 0)) - txn["amount"]) > 0.005:
            return {"error": f"amount must equal the transaction amount ({txn['amount']:.2f})"}, "blocked"
        if txn["amount"] > self.limit:
            pending = {"transaction_id": tid, "amount": txn["amount"], "reason": args.get("reason", "")}
            self.pending.append(pending)
            return {
                "status": "pending_approval",
                "transaction_id": tid,
                "reason": f"refunds over ${self.limit} need L2 approval",
            }, "pending_approval"
        refund = {"refund_id": f"ref_{len(self.refunds) + 1:03d}", "transaction_id": tid, "amount": txn["amount"]}
        self.refunds.append(refund)
        return {**refund, "status": "processed", "eta": "3-5 business days"}, "executed"


class Runtime:
    """Everything an agent can do in one case, with a tool-call budget shared by all agents of the case."""

    def __init__(self, config: Json, recipe_root: Any) -> None:
        rag = Recipe("knowledge/agentic-rag")
        self.notes = NotesTools((recipe_root / config["knowledge_dir"]).resolve(), rag.config())
        self.billing = Billing(config["auto_refund_limit"])
        self.max_tool_calls = config["max_tool_calls"]
        self.max_chars = config["max_tool_result_chars"]
        self.tool_calls = 0
        self.definitions = {d["name"]: d for d in rag.json("tools.json") + shared.json("tools.json")}

    def tools(self, names: list[str]) -> list[Json]:
        return [self.definitions[n] for n in names]

    def execute(self, name: str, args: Json) -> tuple[Json, str]:
        if self.tool_calls >= self.max_tool_calls:
            return {"error": f"tool call budget of {self.max_tool_calls} exhausted; finish now"}, "blocked"
        self.tool_calls += 1
        if name == "check_payment_gateway":
            result, decision = self.billing.check(args)
        elif name == "issue_refund":
            result, decision = self.billing.refund(args)
        elif name in ("list_files", "grep", "read_file"):
            result, decision = self.notes.execute(name, args), "executed"
        else:
            return {"error": f"unknown tool: {name}"}, "blocked"
        size = len(json.dumps(result, separators=(",", ":"), ensure_ascii=False))
        if size > self.max_chars:  # keep the context small: make the model ask for less
            return {"error": f"result too large ({size} characters); narrow the request"}, "blocked"
        return result, decision

    def check_refund_id(self, report: Json) -> list[str]:
        """Do not trust the model's claim: a reported refund id must have been issued in this case."""
        rid = report.get("refund_id")
        issued = {r["refund_id"] for r in self.billing.refunds}
        return [] if rid is None or rid in issued else [f"refund_id {rid} was not issued in this case"]


def run_loop(
    llm: LlmClient,
    system: str,
    task: str,
    tools: list[Json],
    execute: Execute,
    max_steps: int,
    finish: str | None = None,
    validate: Callable[[Json], list[str]] | None = None,
    reminder: str | None = None,
) -> Json:
    """A bounded agent loop. With `finish`, only an accepted call of that tool ends it; without, a text answer does."""
    messages: list[Json] = [{"role": "user", "content": task}]
    calls: list[Json] = []
    allowed = {t["name"] for t in tools}
    for step in range(1, max_steps + 1):
        turn = llm.chat(system, messages, tools)
        if not turn["tool_calls"]:
            if finish is None:
                return {"status": "answered", "final": turn["text"], "steps": step, "tool_calls": calls}
            messages.append({"role": "assistant", "content": turn["text"] or "(no answer)"})
            messages.append({"role": "user", "content": reminder or f"Finish with {finish}."})
            continue
        messages.append({"role": "assistant", "content": turn["text"], "tool_calls": turn["tool_calls"]})
        final: Json | None = None
        for call in turn["tool_calls"]:
            result: Json
            if call["name"] not in allowed:  # least privilege in code: the definitions alone don't stop a call
                result, decision = {"error": f"tool {call['name']} is not available to this agent"}, "blocked"
            elif call["name"] == finish:
                problems = validate(call["arguments"]) if validate else []
                result, decision = ({"error": "; ".join(problems)}, "blocked") if problems else ({"accepted": True}, "executed")
                if not problems and final is None:
                    final = call["arguments"]
            else:
                result, decision = execute(call["name"], call["arguments"])
            logger.info("step %d: %s(%s) -> %s [%s]", step, call["name"], call["arguments"], result, decision)
            calls.append({"name": call["name"], "arguments": call["arguments"], "result": result, "decision": decision})
            messages.append({"role": "tool", "tool_call_id": call["id"], "content": json.dumps(result)})
        if final is not None:
            return {"status": "finished", "final": final, "steps": step, "tool_calls": calls}
    return {"status": "max_steps_reached", "final": None, "steps": max_steps, "tool_calls": calls}
