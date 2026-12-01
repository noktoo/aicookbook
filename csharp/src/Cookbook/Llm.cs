// Minimal provider abstraction (see docs/porting-guide.md):
//   CompleteJsonAsync(system, user, schemaName, schema) -> one call with native structured output
//   ChatAsync(system, messages, tools?)                 -> multi-turn conversation with optional tool use
using System.Runtime.CompilerServices;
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

/// <summary>Embeddings for retrieval: OpenAI, Ollama, or the deterministic hash embedder. Anthropic has none.</summary>
public interface IEmbedder
{
    Task<IReadOnlyList<double[]>> EmbedAsync(IReadOnlyList<string> texts, CancellationToken cancellationToken = default);
}

public interface ILlmClient : IEmbedder
{
    Task<JsonElement> CompleteJsonAsync(string system, string user, string schemaName, JsonElement schema,
        CancellationToken cancellationToken = default);

    Task<Turn> ChatAsync(string system, IReadOnlyList<ChatMessage> messages, IReadOnlyList<ToolDefinition>? tools = null,
        CancellationToken cancellationToken = default);

    /// <summary>The answer as text deltas, without tools.</summary>
    IAsyncEnumerable<string> StreamTextAsync(string system, IReadOnlyList<ChatMessage> messages,
        CancellationToken cancellationToken = default);

    /// <summary>Many independent CompleteJson calls through the provider's batch API (cheaper, results within 24 h).</summary>
    Task<IReadOnlyList<BatchItem>> CompleteJsonBatchAsync(IReadOnlyList<BatchRequest> requests,
        CancellationToken cancellationToken = default);
}

public sealed record BatchRequest(string Id, string System, string User, string SchemaName, JsonElement Schema);

/// <summary>In request order; Value or Error (errored, expired, canceled, llm_error, missing, ...).</summary>
public sealed record BatchItem(string Id, JsonElement? Value, string? Error);

public static class Batches
{
    /// <summary>CompleteJsonBatch for providers without a batch API (Ollama, mock): one call after the other.</summary>
    public static async Task<IReadOnlyList<BatchItem>> SequentialAsync(ILlmClient llm, IReadOnlyList<BatchRequest> requests,
        CancellationToken ct = default)
    {
        var items = new List<BatchItem>();
        foreach (var r in requests)
        {
            try
            {
                items.Add(new BatchItem(r.Id, await llm.CompleteJsonAsync(r.System, r.User, r.SchemaName, r.Schema, ct), null));
            }
            catch (LlmException e)
            {
                items.Add(new BatchItem(r.Id, null, e.Code));
            }
        }
        return items;
    }

    /// <summary>BATCH_POLL_SECONDS (default 10) and BATCH_TIMEOUT_SECONDS (default 24 h, the providers' window).</summary>
    public static (TimeSpan Poll, TimeSpan Timeout) Timing() => (
        TimeSpan.FromSeconds(double.Parse(Environment.GetEnvironmentVariable("BATCH_POLL_SECONDS") ?? "10", System.Globalization.CultureInfo.InvariantCulture)),
        TimeSpan.FromSeconds(double.Parse(Environment.GetEnvironmentVariable("BATCH_TIMEOUT_SECONDS") ?? "86400", System.Globalization.CultureInfo.InvariantCulture)));

    public static (JsonElement? Value, string? Error) Parse(string? text) =>
        string.IsNullOrEmpty(text) ? (null, "llm_error") : (JsonDocument.Parse(text).RootElement.Clone(), null);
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
    public const string DefaultOpenAIEmbeddingModel = "text-embedding-3-small";
    public const string DefaultOllamaEmbeddingModel = "embeddinggemma";

    /// <summary>PROMPT_CACHE=off disables explicit prompt caching (Anthropic); on by default.</summary>
    public static bool PromptCacheEnabled =>
        (Environment.GetEnvironmentVariable("PROMPT_CACHE") ?? "on").ToLowerInvariant() is not ("off" or "false" or "0");

    /// <summary>EMBEDDING_PROVIDER: openai | ollama | hash. EMBEDDING_MODEL overrides the model.</summary>
    public static IEmbedder CreateEmbedder(string provider) => provider.ToLowerInvariant() switch
    {
        "openai" => new OpenAILlmClient(DefaultOpenAIModel),
        "ollama" => new OllamaLlmClient(DefaultOllamaModel),
        "hash" => new HashEmbedder(),
        _ => throw new ArgumentException($"Unknown EMBEDDING_PROVIDER '{provider}' (use openai, ollama or hash)"),
    };

    public static ILlmClient Create(string? provider = null, string? model = null)
    {
        provider = (provider ?? Environment.GetEnvironmentVariable("LLM_PROVIDER") ?? "anthropic").ToLowerInvariant();
        model ??= Environment.GetEnvironmentVariable("LLM_MODEL");
        ILlmClient client = provider switch
        {
            "anthropic" => new AnthropicLlmClient(model ?? DefaultAnthropicModel),
            "openai" => new OpenAILlmClient(model ?? DefaultOpenAIModel),
            "ollama" => new OllamaLlmClient(model ?? DefaultOllamaModel),
            _ => throw new ArgumentException($"Unknown LLM_PROVIDER '{provider}' (use anthropic, openai or ollama; mock is for tests)"),
        };
        // Embeddings: EMBEDDING_PROVIDER if set, else the chat provider; Anthropic has none, so it falls back to OpenAI
        var configured = Environment.GetEnvironmentVariable("EMBEDDING_PROVIDER");
        var embeddingProvider = (string.IsNullOrEmpty(configured) ? (provider == "anthropic" ? "openai" : provider) : configured).ToLowerInvariant();
        return embeddingProvider == provider ? client : new WithEmbeddings(client, () => CreateEmbedder(embeddingProvider));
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
/// <summary>
/// Deterministic, offline embeddings: feature hashing of tokens. Not semantic; for tests and offline demos.
/// Each token is hashed with FNV-1a 32; index = h % dim, sign = -1 if bit 16 of h is set, else +1. L2-normalised.
/// </summary>
public sealed class HashEmbedder(int dim = 256) : IEmbedder
{
    public IReadOnlyList<double[]> Embed(IReadOnlyList<string> texts) => texts.Select(text =>
    {
        var v = new double[dim];
        foreach (var token in TextTools.Tokenize(text))
        {
            var h = TextTools.Fnv1a32(token);
            v[h % (uint)dim] += ((h >> 16) & 1) == 1 ? -1.0 : 1.0;
        }
        var norm = Math.Sqrt(v.Sum(x => x * x));
        return norm > 0 ? v.Select(x => x / norm).ToArray() : v;
    }).ToList();

    public Task<IReadOnlyList<double[]>> EmbedAsync(IReadOnlyList<string> texts, CancellationToken cancellationToken = default) =>
        Task.FromResult(Embed(texts));
}

/// <summary>Chat and structured output from one provider, embeddings from another (created on first use).</summary>
public sealed class WithEmbeddings(ILlmClient llm, Func<IEmbedder> makeEmbedder) : ILlmClient
{
    private readonly Lazy<IEmbedder> _embedder = new(makeEmbedder);

    public Task<JsonElement> CompleteJsonAsync(string system, string user, string schemaName, JsonElement schema,
        CancellationToken cancellationToken = default) => llm.CompleteJsonAsync(system, user, schemaName, schema, cancellationToken);

    public Task<Turn> ChatAsync(string system, IReadOnlyList<ChatMessage> messages, IReadOnlyList<ToolDefinition>? tools = null,
        CancellationToken cancellationToken = default) => llm.ChatAsync(system, messages, tools, cancellationToken);

    public IAsyncEnumerable<string> StreamTextAsync(string system, IReadOnlyList<ChatMessage> messages,
        CancellationToken cancellationToken = default) => llm.StreamTextAsync(system, messages, cancellationToken);

    public Task<IReadOnlyList<BatchItem>> CompleteJsonBatchAsync(IReadOnlyList<BatchRequest> requests,
        CancellationToken cancellationToken = default) => llm.CompleteJsonBatchAsync(requests, cancellationToken);

    public Task<IReadOnlyList<double[]>> EmbedAsync(IReadOnlyList<string> texts, CancellationToken cancellationToken = default) =>
        _embedder.Value.EmbedAsync(texts, cancellationToken);
}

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

    /// <summary>Replays like CompleteJson, request by request (so batch and non-batch runs share fixtures).</summary>
    public Task<IReadOnlyList<BatchItem>> CompleteJsonBatchAsync(IReadOnlyList<BatchRequest> requests,
        CancellationToken cancellationToken = default) => Batches.SequentialAsync(this, requests, cancellationToken);

    /// <summary>Replays mock.stream: one array of text chunks per call.</summary>
    public async IAsyncEnumerable<string> StreamTextAsync(string system, IReadOnlyList<ChatMessage> messages,
        [EnumeratorCancellation] CancellationToken cancellationToken = default)
    {
        lock (Calls)
        {
            Calls.Add(("stream", system, JsonSerializer.Serialize(messages, Json.Options)));
            ChatCalls.Add(messages.ToList());
        }
        var chunks = Next("stream");
        foreach (var chunk in chunks.EnumerateArray())
        {
            await Task.Yield();
            yield return chunk.GetString()!;
        }
    }

    /// <summary>Always the hash embedder: fixtures stay small and deterministic.</summary>
    public Task<IReadOnlyList<double[]>> EmbedAsync(IReadOnlyList<string> texts, CancellationToken cancellationToken = default)
    {
        lock (Calls) Calls.Add(("embed", "", JsonSerializer.Serialize(texts)));
        return Task.FromResult(new HashEmbedder().Embed(texts));
    }
}
