// MCP agent: discover tools from an MCP server and bridge them into the chat tool loop. Spec: recipes/mcp/agent
using System.Text.Json;
using System.Text.Json.Nodes;
using ModelContextProtocol.Client;
using ModelContextProtocol.Protocol;

namespace Cookbook.Mcp;

public sealed record McpAgentInput(string Question);
public sealed record ExecutedMcpTool(string Name, JsonElement Arguments, JsonElement Result);
public sealed record McpAgentResult(string Status, string? Answer, int Steps, IReadOnlyList<string> Tools, IReadOnlyList<ExecutedMcpTool> ToolCalls);

internal sealed record McpAgentConfig(int MaxSteps);

public static class Agent
{
    private static readonly Recipe Recipe = new("mcp/agent");

    /// <summary>SDK-generated schemas differ; normalise to what both providers' strict modes accept.</summary>
    public static JsonElement StrictSchema(JsonElement schema)
    {
        var properties = new JsonObject();
        if (schema.TryGetProperty("properties", out var props))
        {
            foreach (var property in props.EnumerateObject())
            {
                var definition = JsonNode.Parse(property.Value.GetRawText())!.AsObject();
                definition.Remove("title");
                properties[property.Name] = definition;
            }
        }
        var required = new JsonArray(properties.Select(p => (JsonNode?)JsonValue.Create(p.Key)).ToArray());
        return JsonSerializer.SerializeToElement(new JsonObject
        {
            ["type"] = "object",
            ["properties"] = properties,
            ["required"] = required,
            ["additionalProperties"] = false,
        });
    }

    /// <summary>MCP_SERVER_COMMAND (any language, over stdio) or the in-process C# support server.</summary>
    private static async Task<(McpClient Client, IAsyncDisposable? Server)> ConnectAsync(CancellationToken ct)
    {
        var command = Environment.GetEnvironmentVariable("MCP_SERVER_COMMAND");
        if (string.IsNullOrWhiteSpace(command)) return await SupportServer.ConnectInProcessAsync(ct);
        var parts = command.Split(' ', StringSplitOptions.RemoveEmptyEntries);
        var transport = new StdioClientTransport(new StdioClientTransportOptions
        {
            Name = "support-server",
            Command = parts[0],
            Arguments = parts.Skip(1).ToList(),
        });
        return (await McpClient.CreateAsync(transport, cancellationToken: ct), null);
    }

    private static JsonElement Parse(CallToolResult result)
    {
        var text = result.Content.OfType<TextContentBlock>().FirstOrDefault()?.Text ?? "";
        if (result.IsError == true) return JsonSerializer.SerializeToElement(new { error = text });
        try
        {
            var parsed = JsonDocument.Parse(text).RootElement.Clone();
            return parsed.ValueKind == JsonValueKind.Object ? parsed : JsonSerializer.SerializeToElement(new { result = parsed });
        }
        catch (JsonException)
        {
            return JsonSerializer.SerializeToElement(new { text });
        }
    }

    public static async Task<McpAgentResult> RunAsync(ILlmClient llm, McpAgentInput input, CancellationToken ct = default)
    {
        var (client, server) = await ConnectAsync(ct);
        try
        {
            var listed = await client.ListToolsAsync(cancellationToken: ct);
            var tools = listed.Select(t => new ToolDefinition(t.Name, t.Description ?? "", StrictSchema(t.JsonSchema))).ToList();
            var known = tools.Select(t => t.Name).ToHashSet();
            var toolNames = known.Order(StringComparer.Ordinal).ToList();
            var system = Recipe.Prompt("system");
            var maxSteps = Recipe.Config<McpAgentConfig>().MaxSteps;
            var messages = new List<ChatMessage> { ChatMessage.User(input.Question) };
            var executed = new List<ExecutedMcpTool>();

            for (var step = 1; step <= maxSteps; step++)
            {
                var turn = await llm.ChatAsync(system, messages, tools, ct);
                if (turn.ToolCalls.Count == 0) return new McpAgentResult("answered", turn.Text, step, toolNames, executed);

                messages.Add(ChatMessage.AssistantToolCalls(turn.Text, turn.ToolCalls));
                foreach (var call in turn.ToolCalls)
                {
                    var result = known.Contains(call.Name)
                        ? Parse(await client.CallToolAsync(call.Name,
                            call.Arguments.EnumerateObject().ToDictionary(p => p.Name, p => (object?)p.Value.Clone()),
                            cancellationToken: ct))
                        : JsonSerializer.SerializeToElement(new { error = $"unknown tool: {call.Name}" });
                    Console.Error.WriteLine($"mcp {call.Name}({call.Arguments.GetRawText()}) -> {result.GetRawText()}");
                    executed.Add(new ExecutedMcpTool(call.Name, call.Arguments, result));
                    messages.Add(ChatMessage.ToolResult(call.Id, result.GetRawText()));
                }
            }
            return new McpAgentResult("max_steps_reached", null, maxSteps, toolNames, executed);
        }
        finally
        {
            // Lifecycle: always close the session (and a stdio child process)
            await client.DisposeAsync();
            if (server is not null) await server.DisposeAsync();
        }
    }
}
