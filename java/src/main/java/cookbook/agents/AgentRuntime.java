package cookbook.agents;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;
import cookbook.knowledge.AgenticRag;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Shared agent runtime: knowledge-base and billing tools, policy hooks, budgets and a bounded agent
 * loop. Spec: recipes/agents/harness and recipes/agents/multi-agent
 */
public final class AgentRuntime {
    private static final Logger LOG = Logger.getLogger(AgentRuntime.class.getName());
    static final Recipe SHARED = new Recipe("agents");
    private static final Set<String> FILE_TOOLS = Set.of("list_files", "grep", "read_file");

    public record Outcome(ObjectNode result, String decision) {}

    public record LoggedCall(String name, JsonNode arguments, JsonNode result, String decision) {}

    public record IssuedRefund(String refundId, String transactionId, double amount) {}

    public record PendingApproval(String transactionId, double amount, String reason) {}

    public record LoopOutcome(
            String status, JsonNode finalValue, int steps, List<LoggedCall> toolCalls) {}

    public interface Config {
        String knowledgeDir();

        int maxToolCalls();

        int maxToolResultChars();

        int autoRefundLimit();
    }

    @FunctionalInterface
    public interface Execute {
        Outcome apply(String name, JsonNode args);
    }

    private static ObjectNode error(String message) {
        return Recipe.JSON.createObjectNode().put("error", message);
    }

    /**
     * The fake payment gateway, with the refund rules enforced in code (a pre-tool hook), not in
     * the prompt.
     */
    public static final class Billing {
        private final List<JsonNode> transactions = new ArrayList<>();
        private final Map<String, JsonNode> verified = new LinkedHashMap<>();
        private final int limit;
        public final List<IssuedRefund> refunds = new ArrayList<>();
        public final List<PendingApproval> pending = new ArrayList<>();

        Billing(int limit) {
            this.limit = limit;
            SHARED.readAsset("billing.json").path("transactions").forEach(transactions::add);
        }

        Outcome check(JsonNode args) {
            String customer = args.path("customer_id").asText();
            String date = args.path("transaction_date").asText();
            List<JsonNode> found =
                    transactions.stream()
                            .filter(
                                    t ->
                                            t.path("customer_id").asText().equals(customer)
                                                    && t.path("date").asText().equals(date))
                            .toList();
            if (found.isEmpty())
                return new Outcome(
                        error("no transactions for " + customer + " on " + date), "executed");
            ObjectNode result = Recipe.JSON.createObjectNode();
            ArrayNode list = result.putArray("transactions");
            for (JsonNode t : found) {
                verified.put(t.path("transaction_id").asText(), t);
                ObjectNode item = list.addObject();
                item.put("transaction_id", t.path("transaction_id").asText());
                item.set("amount", t.get("amount"));
                item.put("status", t.path("status").asText());
                item.set("duplicate_of", t.get("duplicate_of"));
                item.put("refund_eligible", !t.path("duplicate_of").isNull());
                item.put("payment_method", t.path("payment_method").asText());
            }
            return new Outcome(result, "executed");
        }

        Outcome refund(JsonNode args) {
            String tid = args.path("transaction_id").asText();
            String customer = args.path("customer_id").asText();
            JsonNode txn = verified.get(tid);
            if (txn == null)
                return new Outcome(
                        error("verify transaction " + tid + " with check_payment_gateway first"),
                        "blocked");
            if (!txn.path("customer_id").asText().equals(customer)) {
                return new Outcome(
                        error("transaction " + tid + " does not belong to " + customer), "blocked");
            }
            if (txn.path("duplicate_of").isNull()) {
                return new Outcome(
                        error("transaction " + tid + " is not refund-eligible (not a duplicate)"),
                        "blocked");
            }
            if (refunds.stream().anyMatch(r -> r.transactionId().equals(tid))
                    || pending.stream().anyMatch(p -> p.transactionId().equals(tid))) {
                return new Outcome(
                        error(
                                "transaction "
                                        + tid
                                        + " was already refunded or is pending approval"),
                        "blocked");
            }
            double amount = txn.path("amount").asDouble();
            if (Math.abs(args.path("amount").asDouble(0) - amount) > 0.005) {
                return new Outcome(
                        error(
                                "amount must equal the transaction amount ("
                                        + String.format(Locale.ROOT, "%.2f", amount)
                                        + ")"),
                        "blocked");
            }
            if (amount > limit) {
                pending.add(new PendingApproval(tid, amount, args.path("reason").asText("")));
                return new Outcome(
                        Recipe.JSON
                                .createObjectNode()
                                .put("status", "pending_approval")
                                .put("transaction_id", tid)
                                .put("reason", "refunds over $" + limit + " need L2 approval"),
                        "pending_approval");
            }
            IssuedRefund refund =
                    new IssuedRefund(
                            String.format(Locale.ROOT, "ref_%03d", refunds.size() + 1),
                            tid,
                            amount);
            refunds.add(refund);
            return new Outcome(
                    Recipe.JSON
                            .createObjectNode()
                            .put("refund_id", refund.refundId())
                            .put("transaction_id", tid)
                            .put("amount", amount)
                            .put("status", "processed")
                            .put("eta", "3-5 business days"),
                    "executed");
        }
    }

    public final AgenticRag.NotesTools notes;
    public final Billing billing;
    public final Map<String, Chat.ToolDefinition> definitions = new LinkedHashMap<>();
    private final Config config;
    private int toolCalls;

    public AgentRuntime(Config config, Path recipeRoot) {
        this.config = config;
        Recipe rag = new Recipe("knowledge/agentic-rag");
        this.notes =
                new AgenticRag.NotesTools(
                        recipeRoot.resolve(config.knowledgeDir()).normalize(),
                        rag.config(AgenticRag.Config.class));
        this.billing = new Billing(config.autoRefundLimit());
        TypeReference<List<Chat.ToolDefinition>> type = new TypeReference<>() {};
        Recipe.JSON
                .convertValue(rag.readAsset("tools.json"), type)
                .forEach(d -> definitions.put(d.name(), d));
        Recipe.JSON
                .convertValue(SHARED.readAsset("tools.json"), type)
                .forEach(d -> definitions.put(d.name(), d));
    }

    public List<Chat.ToolDefinition> tools(List<String> names) {
        return names.stream().map(definitions::get).toList();
    }

    public Outcome execute(String name, JsonNode args) {
        if (toolCalls >= config.maxToolCalls()) {
            return new Outcome(
                    error(
                            "tool call budget of "
                                    + config.maxToolCalls()
                                    + " exhausted; finish now"),
                    "blocked");
        }
        toolCalls++;
        Outcome outcome;
        if (name.equals("check_payment_gateway")) outcome = billing.check(args);
        else if (name.equals("issue_refund")) outcome = billing.refund(args);
        else if (FILE_TOOLS.contains(name))
            outcome = new Outcome(notes.execute(name, args), "executed");
        else return new Outcome(error("unknown tool: " + name), "blocked");
        int size = outcome.result().toString().length();
        if (size > config.maxToolResultChars()) {
            return new Outcome(
                    error("result too large (" + size + " characters); narrow the request"),
                    "blocked");
        }
        return outcome;
    }

    /** Do not trust the model's claim: a reported refund id must have been issued in this case. */
    public List<String> checkRefundId(JsonNode report) {
        JsonNode rid = report.path("refund_id");
        if (!rid.isTextual()) return List.of();
        return billing.refunds.stream().anyMatch(r -> r.refundId().equals(rid.asText()))
                ? List.of()
                : List.of("refund_id " + rid.asText() + " was not issued in this case");
    }

    /**
     * A bounded agent loop. With {@code finish}, only an accepted call of that tool ends it;
     * without, a text answer does.
     */
    public static LoopOutcome runLoop(
            LlmClient llm,
            String system,
            String task,
            List<Chat.ToolDefinition> tools,
            Execute execute,
            int maxSteps,
            String finish,
            Function<JsonNode, List<String>> validate,
            String reminder) {
        List<Chat.Message> messages = new ArrayList<>(List.of(Chat.Message.user(task)));
        List<LoggedCall> calls = new ArrayList<>();
        Set<String> allowed = new HashSet<>(tools.stream().map(Chat.ToolDefinition::name).toList());
        for (int step = 1; step <= maxSteps; step++) {
            Chat.Turn turn = llm.chat(system, messages, tools);
            if (turn.toolCalls().isEmpty()) {
                if (finish == null) {
                    return new LoopOutcome(
                            "answered",
                            turn.text() == null
                                    ? null
                                    : Recipe.JSON.getNodeFactory().textNode(turn.text()),
                            step,
                            List.copyOf(calls));
                }
                messages.add(
                        Chat.Message.assistant(
                                turn.text() == null || turn.text().isEmpty()
                                        ? "(no answer)"
                                        : turn.text()));
                messages.add(
                        Chat.Message.user(
                                reminder != null ? reminder : "Finish with " + finish + "."));
                continue;
            }
            messages.add(Chat.Message.assistantToolCalls(turn.text(), turn.toolCalls()));
            JsonNode finalValue = null;
            for (Chat.ToolCall call : turn.toolCalls()) {
                Outcome outcome;
                if (!allowed.contains(call.name())) {
                    // Least privilege in code: the definitions alone don't stop a call
                    outcome =
                            new Outcome(
                                    error(
                                            "tool "
                                                    + call.name()
                                                    + " is not available to this agent"),
                                    "blocked");
                } else if (call.name().equals(finish)) {
                    List<String> problems =
                            validate != null ? validate.apply(call.arguments()) : List.of();
                    outcome =
                            problems.isEmpty()
                                    ? new Outcome(
                                            Recipe.JSON.createObjectNode().put("accepted", true),
                                            "executed")
                                    : new Outcome(error(String.join("; ", problems)), "blocked");
                    if (problems.isEmpty() && finalValue == null) finalValue = call.arguments();
                } else {
                    outcome = execute.apply(call.name(), call.arguments());
                }
                int current = step;
                Outcome logged = outcome;
                LOG.info(
                        () ->
                                "step "
                                        + current
                                        + ": "
                                        + call.name()
                                        + "("
                                        + call.arguments()
                                        + ") -> "
                                        + logged.result()
                                        + " ["
                                        + logged.decision()
                                        + "]");
                calls.add(
                        new LoggedCall(
                                call.name(),
                                call.arguments(),
                                outcome.result(),
                                outcome.decision()));
                messages.add(Chat.Message.toolResult(call.id(), outcome.result().toString()));
            }
            if (finalValue != null)
                return new LoopOutcome("finished", finalValue, step, List.copyOf(calls));
        }
        return new LoopOutcome("max_steps_reached", null, maxSteps, List.copyOf(calls));
    }
}
