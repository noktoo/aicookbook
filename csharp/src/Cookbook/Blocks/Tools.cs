// Building block 03 · Tools: the model asks, code executes, in a bounded loop. Spec: recipes/building-blocks/03-tools
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Cookbook.Blocks;

public sealed record ToolsInput(string Question);
public sealed record ExecutedTool(string Name, JsonElement Arguments, JsonElement Result);
public sealed record ToolsResult(string Status, string? Answer, int Steps, IReadOnlyList<ExecutedTool> ToolCalls);

internal sealed record ToolsConfig(int MaxSteps);

public static class Tools
{
    private static readonly Recipe Recipe = new("building-blocks/03-tools");

    /// <summary>A read-only lookup in local data: deterministic, testable, no network.</summary>
    public static JsonElement GetOrderStatus(string orderId)
    {
        var order = Recipe.ReadAsset<List<JsonObject>>("data/orders.json")
            .FirstOrDefault(o => (string?)o["order_id"] == orderId);
        return JsonSerializer.SerializeToElement((JsonNode?)order ?? new JsonObject { ["error"] = $"order not found: {orderId}" });
    }

    // Errors are returned as tool results, so the model can react to them
    private static JsonElement Execute(string name, JsonElement arguments) => name switch
    {
        "get_order_status" => GetOrderStatus(arguments.GetProperty("order_id").GetString() ?? ""),
        _ => JsonSerializer.SerializeToElement(new { error = $"unknown tool: {name}" }),
    };

    public static async Task<ToolsResult> RunAsync(ILlmClient llm, ToolsInput input, CancellationToken ct = default)
    {
        var system = Recipe.Prompt("system");
        var tools = Recipe.ReadAsset<List<ToolDefinition>>("tools.json");
        var maxSteps = Recipe.Config<ToolsConfig>().MaxSteps;
        var messages = new List<ChatMessage> { ChatMessage.User(input.Question) };
        var executed = new List<ExecutedTool>();

        for (var step = 1; step <= maxSteps; step++)
        {
            var turn = await llm.ChatAsync(system, messages, tools, ct);
            if (turn.ToolCalls.Count == 0) return new ToolsResult("answered", turn.Text, step, executed);

            messages.Add(ChatMessage.AssistantToolCalls(turn.Text, turn.ToolCalls));
            foreach (var call in turn.ToolCalls)
            {
                var result = Execute(call.Name, call.Arguments);
                Console.Error.WriteLine($"tool {call.Name}({call.Arguments.GetRawText()}) -> {result.GetRawText()}");
                executed.Add(new ExecutedTool(call.Name, call.Arguments, result));
                messages.Add(ChatMessage.ToolResult(call.Id, result.GetRawText()));
            }
        }

        Console.Error.WriteLine("max steps reached");
        return new ToolsResult("max_steps_reached", null, maxSteps, executed);
    }
}
