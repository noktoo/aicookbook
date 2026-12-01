// Minimal provider abstraction (see docs/porting-guide.md):
//   CompleteJsonAsync(system, user, schemaName, schema) -> one call with native structured output
//   ChatAsync(system, messages, tools?)                 -> multi-turn conversation with optional tool use
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;

namespace Cookbook;

public sealed record ToolCall(string Id, string Name, JsonElement Arguments);

/// <summary>Provider-neutral message: user/assistant text, assistant tool calls, or a tool result.</summary>
public sealed record ChatMessage(
    string Role,
    string? Content,
    [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] IReadOnlyList<ToolCall>? ToolCalls = null,
    [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? ToolCallId = null)
{
    public static ChatMessage User(string content) => new("user", content);
    public static ChatMessage Assistant(string? content) => new("assistant", content);
    public static ChatMessage AssistantToolCalls(string? content, IReadOnlyList<ToolCall> calls) => new("assistant", content, calls);
    public static ChatMessage ToolResult(string toolCallId, string content) => new("tool", content, ToolCallId: toolCallId);
}

public sealed record Turn(string? Text, IReadOnlyList<ToolCall> ToolCalls);
public sealed record ToolDefinition(string Name, string Description, JsonElement InputSchema);

public interface ILlmClient
{
    Task<JsonElement> CompleteJsonAsync(string system, string user, string schemaName, JsonElement schema,
        CancellationToken cancellationToken = default);

    Task<Turn> ChatAsync(string system, IReadOnlyList<ChatMessage> messages, IReadOnlyList<ToolDefinition>? tools = null,
        CancellationToken cancellationToken = default);
}

/// <summary>The provider failed or did not return a usable answer. <c>Retryable</c> marks transient errors.</summary>
public sealed class LlmException(string message, string code = "llm_error", bool retryable = false) : Exception(message)
{
    public static readonly IReadOnlySet<string> RetryableCodes = new HashSet<string> { "overloaded", "rate_limited", "timeout" };
    public string Code { get; } = code;
    public bool Retryable { get; } = retryable;
}

public static class LlmClients
{
    public const string DefaultAnthropicModel = "claude-sonnet-5-5";
    public const string DefaultOpenAIModel = "gpt-5.4-mini";
    public const string DefaultOllamaModel = "qwen3:8b";

    public static ILlmClient Create(string? provider = null, string? model = null)
    {
        provider ??= Environment.GetEnvironmentVariable("LLM_PROVIDER") ?? "anthropic";
        model ??= Environment.GetEnvironmentVariable("LLM_MODEL");
        return provider.ToLowerInvariant() switch
        {
            "anthropic" => new AnthropicLlmClient(model ?? DefaultAnthropicModel),
            "openai" => new OpenAILlmClient(model ?? DefaultOpenAIModel),
            "ollama" => new OllamaLlmClient(model ?? DefaultOllamaModel),
            _ => throw new ArgumentException($"Unknown LLM_PROVIDER '{provider}' (use anthropic, openai or ollama; mock is for tests)"),
        };
    }

    /// <summary>Typed helper: one structured call, deserialized with snake_case naming.</summary>
    public static async Task<T> AskAsync<T>(this ILlmClient llm, Recipe recipe, string system, string user, string schemaName,
        CancellationToken cancellationToken = default) =>
        Json.Deserialize<T>(await llm.CompleteJsonAsync(system, user, schemaName, recipe.Schema(schemaName), cancellationToken));
}

/// <summary>
/// Replays canned responses: by schema name for CompleteJsonAsync, under "chat" for ChatAsync.
/// An array is replayed item by item. An item {"$error": code} throws LlmException(code);
/// overloaded, rate_limited and timeout are retryable.
/// </summary>
public sealed class MockLlmClient : ILlmClient
{
    private readonly Dictionary<string, Queue<JsonNode?>> _queues;
    public List<(string SchemaName, string System, string User)> Calls { get; } = [];
    public List<IReadOnlyList<ChatMessage>> ChatCalls { get; } = [];

    public MockLlmClient(JsonObject responses) =>
        _queues = responses.ToDictionary(
            entry => entry.Key,
            entry => entry.Value is JsonArray array
                ? new Queue<JsonNode?>(array.Select(item => item?.DeepClone()))
                : new Queue<JsonNode?>([entry.Value?.DeepClone()]));

    private JsonElement Next(string key)
    {
        lock (_queues)
        {
            if (!_queues.TryGetValue(key, out var queue) || queue.Count == 0)
                throw new LlmException($"mock: no (more) responses for '{key}'");
            var item = queue.Dequeue();
            if (item is JsonObject obj && obj.TryGetPropertyValue("$error", out var error))
            {
                var code = error!.GetValue<string>();
                throw new LlmException($"mock error: {code}", code, LlmException.RetryableCodes.Contains(code));
            }
            return JsonSerializer.SerializeToElement(item);
        }
    }

    public Task<JsonElement> CompleteJsonAsync(string system, string user, string schemaName, JsonElement schema,
        CancellationToken cancellationToken = default)
    {
        lock (Calls) Calls.Add((schemaName, system, user)); // parallel workflows call concurrently
        return Task.FromResult(Next(schemaName));
    }

    public Task<Turn> ChatAsync(string system, IReadOnlyList<ChatMessage> messages, IReadOnlyList<ToolDefinition>? tools = null,
        CancellationToken cancellationToken = default)
    {
        lock (Calls)
        {
            Calls.Add(("chat", system, JsonSerializer.Serialize(messages, Json.Options)));
            ChatCalls.Add(messages.ToList());
        }
        return Task.FromResult(Json.Deserialize<Turn>(Next("chat")));
    }
}
