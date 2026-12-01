// Local models via Ollama's native /api/chat: JSON schema in "format", function tools. Plain HTTP, no SDK.
using System.Net;
using System.Net.Http.Headers;
using System.Runtime.CompilerServices;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Cookbook;

public sealed class OllamaLlmClient : ILlmClient
{
    public const string DefaultHost = "http://localhost:11434";

    private readonly string _model;
    private readonly string _host;
    private readonly HttpClient _http;
    private readonly JsonNode? _think = Think(Environment.GetEnvironmentVariable("OLLAMA_THINK"));
    private int _callIds;

    /// <summary>OLLAMA_THINK: unset = model default, true/false, or a model-defined level such as "low".</summary>
    private static JsonNode? Think(string? value) => value?.ToLowerInvariant() switch
    {
        null or "" => null,
        "true" => JsonValue.Create(true),
        "false" => JsonValue.Create(false),
        _ => JsonValue.Create(value),
    };

    private readonly string _embeddingModel;

    public OllamaLlmClient(string model, string? host = null, HttpClient? http = null, string? embeddingModel = null)
    {
        _model = model;
        _embeddingModel = embeddingModel
            ?? (Environment.GetEnvironmentVariable("EMBEDDING_MODEL") is { Length: > 0 } m ? m : LlmClients.DefaultOllamaEmbeddingModel);
        var configured = host ?? Environment.GetEnvironmentVariable("OLLAMA_HOST");
        var raw = (string.IsNullOrEmpty(configured) ? DefaultHost : configured).TrimEnd('/');
        _host = raw.StartsWith("http://", StringComparison.Ordinal) || raw.StartsWith("https://", StringComparison.Ordinal)
            ? raw : $"http://{raw}";
        _http = http ?? new HttpClient { Timeout = TimeSpan.FromMinutes(5) };
        // Only for ollama.com; a local server needs no key
        if (Environment.GetEnvironmentVariable("OLLAMA_API_KEY") is { Length: > 0 } key)
            _http.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", key);
    }

    public async Task<JsonElement> CompleteJsonAsync(string system, string user, string schemaName, JsonElement schema,
        CancellationToken cancellationToken = default)
    {
        Console.Error.WriteLine($"ollama {_model} -> {schemaName}");
        var body = new JsonObject
        {
            ["model"] = _model,
            ["messages"] = new JsonArray(Text("system", system), Text("user", user)),
            ["format"] = JsonNode.Parse(schema.GetRawText()),
            ["stream"] = false,
        };
        var message = await Telemetry.ObserveAsync("ollama", _model, "chat", schemaName, usage => PostAsync(body, schemaName, usage, cancellationToken));
        var content = (string?)message["content"];
        if (string.IsNullOrEmpty(content)) throw new LlmException($"{schemaName}: empty output");
        try
        {
            return JsonDocument.Parse(content).RootElement.Clone();
        }
        catch (JsonException)
        {
            throw new LlmException($"{schemaName}: output is not JSON");
        }
    }

    public async Task<Turn> ChatAsync(string system, IReadOnlyList<ChatMessage> messages, IReadOnlyList<ToolDefinition>? tools = null,
        CancellationToken cancellationToken = default)
    {
        Console.Error.WriteLine($"ollama {_model} -> chat ({messages.Count} messages)");
        var all = new JsonArray(Text("system", system));
        foreach (var m in ToOllama(messages)) all.Add(m);
        var body = new JsonObject { ["model"] = _model, ["messages"] = all, ["stream"] = false };
        if (tools is { Count: > 0 })
        {
            body["tools"] = new JsonArray(tools.Select(t => (JsonNode)new JsonObject
            {
                ["type"] = "function",
                ["function"] = new JsonObject
                {
                    ["name"] = t.Name,
                    ["description"] = t.Description,
                    ["parameters"] = JsonNode.Parse(t.InputSchema.GetRawText()),
                },
            }).ToArray());
        }
        var message = await Telemetry.ObserveAsync("ollama", _model, "chat", null, usage => PostAsync(body, "chat", usage, cancellationToken));
        var calls = new List<ToolCall>();
        if (message["tool_calls"] is JsonArray toolCalls)
        {
            foreach (var call in toolCalls)
            {
                // Ollama's tool calls carry no id; the neutral format needs one to pair results with calls
                var function = call!["function"]!;
                var arguments = function["arguments"] switch
                {
                    JsonValue v when v.TryGetValue<string>(out var s) => JsonDocument.Parse(s).RootElement.Clone(),
                    JsonNode n => JsonSerializer.SerializeToElement(n),
                    null => JsonSerializer.SerializeToElement(new JsonObject()),
                };
                calls.Add(new ToolCall($"ollama_call_{Interlocked.Increment(ref _callIds)}", (string)function["name"]!, arguments));
            }
        }
        var text = (string?)message["content"];
        return new Turn(string.IsNullOrEmpty(text) ? null : text, calls);
    }

    private static JsonObject Text(string role, string? content) => new() { ["role"] = role, ["content"] = content ?? "" };

    /// <summary>Neutral messages -> Ollama: tool calls as { function: { name, arguments } }, tool results carry the tool's name.</summary>
    internal static List<JsonObject> ToOllama(IReadOnlyList<ChatMessage> messages)
    {
        var output = new List<JsonObject>();
        var names = new Dictionary<string, string>();
        foreach (var m in messages)
        {
            if (m.Role == "tool")
            {
                var message = Text("tool", m.Content);
                message["tool_name"] = names.GetValueOrDefault(m.ToolCallId ?? "", "");
                output.Add(message);
            }
            else if (m.ToolCalls is { Count: > 0 } calls)
            {
                names = calls.ToDictionary(c => c.Id, c => c.Name);
                var message = Text("assistant", m.Content);
                message["tool_calls"] = new JsonArray(calls.Select(c => (JsonNode)new JsonObject
                {
                    ["function"] = new JsonObject { ["name"] = c.Name, ["arguments"] = JsonNode.Parse(c.Arguments.GetRawText()) },
                }).ToArray());
                output.Add(message);
            }
            else
            {
                output.Add(Text(m.Role, m.Content));
            }
        }
        return output;
    }

    /// <summary>No batch API; local models cost nothing per token anyway.</summary>
    public Task<IReadOnlyList<BatchItem>> CompleteJsonBatchAsync(IReadOnlyList<BatchRequest> requests,
        CancellationToken cancellationToken = default) => Batches.SequentialAsync(this, requests, cancellationToken);

    public IAsyncEnumerable<string> StreamTextAsync(string system, IReadOnlyList<ChatMessage> messages,
        CancellationToken cancellationToken = default)
    {
        Console.Error.WriteLine($"ollama {_model} -> stream ({messages.Count} messages)");
        var all = new JsonArray(Text("system", system));
        foreach (var m in ToOllama(messages)) all.Add(m);
        var body = new JsonObject { ["model"] = _model, ["messages"] = all, ["stream"] = true };
        if (_think is not null) body["think"] = _think.DeepClone();
        return Telemetry.ObserveStreamAsync("ollama", _model, (usage, ct) => Deltas(body, usage, ct), cancellationToken);
    }

    /// <summary>NDJSON: one JSON object per line, the last one has done: true and the token counts.</summary>
    private async IAsyncEnumerable<string> Deltas(JsonObject body, Usage usage, [EnumeratorCancellation] CancellationToken cancellationToken)
    {
        using var response = await OpenAsync("/api/chat", body, "stream", _model, cancellationToken);
        using var reader = new StreamReader(await response.Content.ReadAsStreamAsync(cancellationToken), Encoding.UTF8);
        while (await reader.ReadLineAsync(cancellationToken) is { } line)
        {
            if (string.IsNullOrWhiteSpace(line)) continue;
            var chunk = JsonNode.Parse(line)!.AsObject();
            if ((string?)chunk["error"] is { } error) throw new LlmException($"Ollama: {error}", "stream_error");
            if ((string?)chunk["message"]?["content"] is { Length: > 0 } text) yield return text;
            if ((bool?)chunk["done"] == true) usage.Set((long?)chunk["prompt_eval_count"], (long?)chunk["eval_count"]);
        }
    }

    public async Task<IReadOnlyList<double[]>> EmbedAsync(IReadOnlyList<string> texts, CancellationToken cancellationToken = default)
    {
        Console.Error.WriteLine($"ollama {_embeddingModel} -> embed ({texts.Count} texts)");
        var body = new JsonObject { ["model"] = _embeddingModel, ["input"] = new JsonArray(texts.Select(t => (JsonNode)t).ToArray()) };
        var payload = await Telemetry.ObserveAsync("ollama", _embeddingModel, "embeddings", null, async usage =>
        {
            var p = await RequestAsync("/api/embed", body, "embed", _embeddingModel, cancellationToken);
            usage.Set((long?)p["prompt_eval_count"], 0);
            return p;
        });
        return payload["embeddings"] is JsonArray vectors
            ? vectors.Select(v => v!.AsArray().Select(x => x!.GetValue<double>()).ToArray()).ToList()
            : [];
    }

    private async Task<JsonObject> PostAsync(JsonObject body, string what, Usage usage, CancellationToken cancellationToken)
    {
        if (_think is not null) body["think"] = _think.DeepClone();
        var payload = await RequestAsync("/api/chat", body, what, _model, cancellationToken);
        usage.Set((long?)payload["prompt_eval_count"], (long?)payload["eval_count"]);
        if ((string?)payload["done_reason"] == "length")
            throw new LlmException($"{what}: output hit the length limit", "max_tokens");
        return payload["message"] as JsonObject ?? new JsonObject();
    }

    private async Task<JsonObject> RequestAsync(string path, JsonObject body, string what, string model, CancellationToken cancellationToken)
    {
        using var response = await OpenAsync(path, body, what, model, cancellationToken);
        return JsonNode.Parse(await response.Content.ReadAsStringAsync(cancellationToken))!.AsObject();
    }

    /// <summary>POST and return the response once the headers arrived and the status is OK; HTTP and connection errors become LlmException.</summary>
    private async Task<HttpResponseMessage> OpenAsync(string path, JsonObject body, string what, string model, CancellationToken cancellationToken)
    {
        HttpResponseMessage response;
        try
        {
            using var request = new HttpRequestMessage(HttpMethod.Post, $"{_host}{path}")
            {
                Content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json"),
            };
            response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cancellationToken);
        }
        catch (TaskCanceledException) when (!cancellationToken.IsCancellationRequested)
        {
            throw new LlmException($"{what}: Ollama timed out", "timeout", retryable: true);
        }
        catch (HttpRequestException)
        {
            throw new LlmException($"Ollama not reachable at {_host} (is `ollama serve` running?)", "unreachable");
        }
        if (response.IsSuccessStatusCode) return response;
        using (response)
        {
            throw HttpError((int)response.StatusCode, await response.Content.ReadAsStringAsync(cancellationToken), model);
        }
    }

    private static LlmException HttpError(int status, string text, string model)
    {
        var detail = text;
        try
        {
            detail = (string?)JsonNode.Parse(text)?["error"] ?? text;
        }
        catch (JsonException)
        {
            // not JSON: keep the raw text
        }
        return status switch
        {
            (int)HttpStatusCode.NotFound => new LlmException($"Ollama: {detail} (try `ollama pull {model}`)", "model_not_found"),
            (int)HttpStatusCode.TooManyRequests => new LlmException($"Ollama: {detail}", "rate_limited", retryable: true),
            >= 500 => new LlmException($"Ollama: {detail}", "overloaded", retryable: true),
            _ => new LlmException($"Ollama: HTTP {status}: {detail}", $"http_{status}"),
        };
    }
}
