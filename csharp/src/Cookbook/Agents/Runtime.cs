// Shared agent runtime: knowledge-base and billing tools, policy hooks, budgets and a bounded agent loop.
// Spec: recipes/agents/harness and recipes/agents/multi-agent
using System.Globalization;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.Json.Nodes;
using Cookbook.Knowledge;

namespace Cookbook.Agents;

public sealed record LoggedCall(string Name, JsonElement Arguments, JsonElement Result, string Decision);
public sealed record IssuedRefund(string RefundId, string TransactionId, double Amount);
public sealed record PendingApproval(string TransactionId, double Amount, string Reason);
public sealed record LoopOutcome(string Status, JsonElement? Final, int Steps, List<LoggedCall> ToolCalls);

internal sealed record Transaction(
    string TransactionId, string CustomerId, string Date, double Amount, string Status, string? DuplicateOf, string PaymentMethod);
internal sealed record BillingData(List<Transaction> Transactions);

public interface IRuntimeConfig
{
    string KnowledgeDir { get; }
    int MaxToolCalls { get; }
    int MaxToolResultChars { get; }
    int AutoRefundLimit { get; }
}

/// <summary>The fake payment gateway, with the refund rules enforced in code (a pre-tool hook), not in the prompt.</summary>
public sealed class Billing(int limit)
{
    private readonly List<Transaction> _transactions = Runtime.Shared.ReadAsset<BillingData>("billing.json").Transactions;
    private readonly Dictionary<string, Transaction> _verified = new();

    public List<IssuedRefund> Refunds { get; } = [];
    public List<PendingApproval> Pending { get; } = [];

    private static string Text(JsonElement args, string name) =>
        args.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString()! : "";

    public (JsonObject, string) Check(JsonElement args)
    {
        var customer = Text(args, "customer_id");
        var date = Text(args, "transaction_date");
        var found = _transactions.Where(t => t.CustomerId == customer && t.Date == date).ToList();
        if (found.Count == 0) return (new JsonObject { ["error"] = $"no transactions for {customer} on {date}" }, "executed");
        foreach (var t in found) _verified[t.TransactionId] = t;
        var list = new JsonArray(found.Select(t => (JsonNode)new JsonObject
        {
            ["transaction_id"] = t.TransactionId,
            ["amount"] = t.Amount,
            ["status"] = t.Status,
            ["duplicate_of"] = t.DuplicateOf,
            ["refund_eligible"] = t.DuplicateOf is not null,
            ["payment_method"] = t.PaymentMethod,
        }).ToArray());
        return (new JsonObject { ["transactions"] = list }, "executed");
    }

    public (JsonObject, string) Refund(JsonElement args)
    {
        static (JsonObject, string) Blocked(string message) => (new JsonObject { ["error"] = message }, "blocked");
        var tid = Text(args, "transaction_id");
        var customer = Text(args, "customer_id");
        if (!_verified.TryGetValue(tid, out var txn)) return Blocked($"verify transaction {tid} with check_payment_gateway first");
        if (txn.CustomerId != customer) return Blocked($"transaction {tid} does not belong to {customer}");
        if (txn.DuplicateOf is null) return Blocked($"transaction {tid} is not refund-eligible (not a duplicate)");
        if (Refunds.Any(r => r.TransactionId == tid) || Pending.Any(p => p.TransactionId == tid))
            return Blocked($"transaction {tid} was already refunded or is pending approval");
        var amount = args.TryGetProperty("amount", out var a) && a.ValueKind == JsonValueKind.Number ? a.GetDouble() : 0;
        if (Math.Abs(amount - txn.Amount) > 0.005)
            return Blocked($"amount must equal the transaction amount ({txn.Amount.ToString("F2", CultureInfo.InvariantCulture)})");
        if (txn.Amount > limit)
        {
            Pending.Add(new PendingApproval(tid, txn.Amount, Text(args, "reason")));
            return (new JsonObject
            {
                ["status"] = "pending_approval",
                ["transaction_id"] = tid,
                ["reason"] = $"refunds over ${limit} need L2 approval",
            }, "pending_approval");
        }
        var refund = new IssuedRefund($"ref_{Refunds.Count + 1:000}", tid, txn.Amount);
        Refunds.Add(refund);
        return (new JsonObject
        {
            ["refund_id"] = refund.RefundId,
            ["transaction_id"] = tid,
            ["amount"] = txn.Amount,
            ["status"] = "processed",
            ["eta"] = "3-5 business days",
        }, "executed");
    }
}

/// <summary>Everything an agent can do in one case, with a tool-call budget shared by all agents of the case.</summary>
public sealed class Runtime
{
    internal static readonly Recipe Shared = new("agents");
    private static readonly JsonSerializerOptions Compact = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };
    private static readonly HashSet<string> FileTools = ["list_files", "grep", "read_file"];

    private readonly IRuntimeConfig _config;
    private int _toolCalls;

    public NotesTools Notes { get; }
    public Billing Billing { get; }
    public IReadOnlyDictionary<string, ToolDefinition> Definitions { get; }

    public Runtime(IRuntimeConfig config, string recipeRoot)
    {
        _config = config;
        var rag = new Recipe("knowledge/agentic-rag");
        Notes = new NotesTools(Path.GetFullPath(Path.Combine(recipeRoot, config.KnowledgeDir)), rag.Config<AgenticRagConfig>());
        Billing = new Billing(config.AutoRefundLimit);
        Definitions = rag.ReadAsset<List<ToolDefinition>>("tools.json")
            .Concat(Shared.ReadAsset<List<ToolDefinition>>("tools.json"))
            .ToDictionary(d => d.Name);
    }

    public List<ToolDefinition> Tools(IEnumerable<string> names) => names.Select(n => Definitions[n]).ToList();

    public Task<(JsonObject, string)> ExecuteAsync(string name, JsonElement args) => Task.FromResult(Execute(name, args));

    public (JsonObject, string) Execute(string name, JsonElement args)
    {
        if (_toolCalls >= _config.MaxToolCalls)
            return (new JsonObject { ["error"] = $"tool call budget of {_config.MaxToolCalls} exhausted; finish now" }, "blocked");
        _toolCalls++;
        (JsonObject Result, string Decision) outcome;
        if (name == "check_payment_gateway") outcome = Billing.Check(args);
        else if (name == "issue_refund") outcome = Billing.Refund(args);
        else if (FileTools.Contains(name)) outcome = (Notes.Execute(name, args), "executed");
        else return (new JsonObject { ["error"] = $"unknown tool: {name}" }, "blocked");
        var size = outcome.Result.ToJsonString(Compact).Length;
        if (size > _config.MaxToolResultChars)
            return (new JsonObject { ["error"] = $"result too large ({size} characters); narrow the request" }, "blocked");
        return outcome;
    }

    /// <summary>Do not trust the model's claim: a reported refund id must have been issued in this case.</summary>
    public List<string> CheckRefundId(JsonElement report)
    {
        if (!report.TryGetProperty("refund_id", out var rid) || rid.ValueKind != JsonValueKind.String) return [];
        var id = rid.GetString()!;
        return Billing.Refunds.Any(r => r.RefundId == id) ? [] : [$"refund_id {id} was not issued in this case"];
    }

    /// <summary>A bounded agent loop. With <paramref name="finish"/>, only an accepted call of that tool ends it; without, a text answer does.</summary>
    public static async Task<LoopOutcome> RunLoopAsync(
        ILlmClient llm, string system, string task, List<ToolDefinition> tools,
        Func<string, JsonElement, Task<(JsonObject, string)>> execute, int maxSteps,
        string? finish = null, Func<JsonElement, List<string>>? validate = null, string? reminder = null,
        CancellationToken ct = default)
    {
        var messages = new List<ChatMessage> { ChatMessage.User(task) };
        var calls = new List<LoggedCall>();
        var allowed = tools.Select(t => t.Name).ToHashSet();
        for (var step = 1; step <= maxSteps; step++)
        {
            var turn = await llm.ChatAsync(system, messages, tools, ct);
            if (turn.ToolCalls.Count == 0)
            {
                if (finish is null)
                    return new LoopOutcome("answered", turn.Text is null ? null : JsonSerializer.SerializeToElement(turn.Text), step, calls);
                messages.Add(ChatMessage.Assistant(string.IsNullOrEmpty(turn.Text) ? "(no answer)" : turn.Text));
                messages.Add(ChatMessage.User(reminder ?? $"Finish with {finish}."));
                continue;
            }
            messages.Add(ChatMessage.AssistantToolCalls(turn.Text, turn.ToolCalls));
            JsonElement? final = null;
            foreach (var call in turn.ToolCalls)
            {
                JsonObject result;
                string decision;
                if (!allowed.Contains(call.Name))
                {
                    // Least privilege in code: the definitions alone don't stop a call
                    (result, decision) = (new JsonObject { ["error"] = $"tool {call.Name} is not available to this agent" }, "blocked");
                }
                else if (call.Name == finish)
                {
                    var problems = validate?.Invoke(call.Arguments) ?? [];
                    (result, decision) = problems.Count > 0
                        ? (new JsonObject { ["error"] = string.Join("; ", problems) }, "blocked")
                        : (new JsonObject { ["accepted"] = true }, "executed");
                    if (problems.Count == 0 && final is null) final = call.Arguments;
                }
                else
                {
                    (result, decision) = await execute(call.Name, call.Arguments);
                }
                var json = result.ToJsonString();
                Console.Error.WriteLine($"step {step}: {call.Name}({call.Arguments.GetRawText()}) -> {json} [{decision}]");
                calls.Add(new LoggedCall(call.Name, call.Arguments, JsonSerializer.SerializeToElement(result), decision));
                messages.Add(ChatMessage.ToolResult(call.Id, json));
            }
            if (final is not null) return new LoopOutcome("finished", final, step, calls);
        }
        return new LoopOutcome("max_steps_reached", null, maxSteps, calls);
    }
}
