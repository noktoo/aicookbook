// Minimal provider abstraction: one method that returns schema-conform JSON.
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Cookbook;

public interface ILlmClient
{
    Task<JsonElement> CompleteJsonAsync(string system, string user, string schemaName, JsonElement schema,
        CancellationToken cancellationToken = default);
}

public sealed class LlmException(string message) : Exception(message);

public static class LlmClients
{
    public const string DefaultAnthropicModel = "claude-sonnet-5-5";
    public const string DefaultOpenAIModel = "gpt-5.4-mini";

    public static ILlmClient Create(string? provider = null, string? model = null)
    {
        provider ??= Environment.GetEnvironmentVariable("LLM_PROVIDER") ?? "anthropic";
        model ??= Environment.GetEnvironmentVariable("LLM_MODEL");
        return provider.ToLowerInvariant() switch
        {
            "anthropic" => new AnthropicLlmClient(model ?? DefaultAnthropicModel),
            "openai" => new OpenAILlmClient(model ?? DefaultOpenAIModel),
            _ => throw new ArgumentException($"Unknown LLM_PROVIDER '{provider}' (use anthropic or openai; mock is for tests)"),
        };
    }

    /// <summary>Typed helper: one structured call, deserialized with snake_case naming.</summary>
    public static async Task<T> AskAsync<T>(this ILlmClient llm, Recipe recipe, string system, string user, string schemaName,
        CancellationToken cancellationToken = default) =>
        Json.Deserialize<T>(await llm.CompleteJsonAsync(system, user, schemaName, recipe.Schema(schemaName), cancellationToken));
}

/// <summary>Replays canned responses by schema name. An array is replayed item by item.</summary>
public sealed class MockLlmClient : ILlmClient
{
    private readonly Dictionary<string, Queue<JsonNode?>> _queues;
    public List<(string SchemaName, string System, string User)> Calls { get; } = [];

    public MockLlmClient(JsonObject responses) =>
        _queues = responses.ToDictionary(
            entry => entry.Key,
            entry => entry.Value is JsonArray array
                ? new Queue<JsonNode?>(array.Select(item => item?.DeepClone()))
                : new Queue<JsonNode?>([entry.Value?.DeepClone()]));

    public Task<JsonElement> CompleteJsonAsync(string system, string user, string schemaName, JsonElement schema,
        CancellationToken cancellationToken = default)
    {
        lock (Calls) Calls.Add((schemaName, system, user)); // parallel workflows call concurrently
        lock (_queues)
        {
            if (!_queues.TryGetValue(schemaName, out var queue) || queue.Count == 0)
                throw new LlmException($"mock: no (more) responses for schema '{schemaName}'");
            return Task.FromResult(JsonSerializer.SerializeToElement(queue.Dequeue()));
        }
    }
}
