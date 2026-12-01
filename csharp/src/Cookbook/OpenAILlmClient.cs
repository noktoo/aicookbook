using System.Runtime.CompilerServices;
using System.Text.Json;
using System.ClientModel;
using System.Text.Json.Nodes;
using OpenAI.Batch;
using OpenAI.Embeddings;
using OpenAI.Files;
using OpenAI.Responses;

namespace Cookbook;

/// <summary>OpenAI via the Responses API with strict JSON schema output.</summary>
public sealed class OpenAILlmClient(string model, ResponsesClient? client = null, EmbeddingClient? embeddingClient = null,
    OpenAIFileClient? fileClient = null, BatchClient? batchClient = null) : ILlmClient
{
    private static string ApiKey() =>
        Environment.GetEnvironmentVariable("OPENAI_API_KEY") ?? throw new InvalidOperationException("OPENAI_API_KEY is not set");

    private readonly Lazy<OpenAIFileClient> _files = new(() => fileClient ?? new OpenAIFileClient(ApiKey()));
    private readonly Lazy<BatchClient> _batches = new(() => batchClient ?? new BatchClient(ApiKey()));

    /// <summary>Batch API: a JSONL file of /v1/responses requests, one batch, polled, output file matched by custom_id.</summary>
    public async Task<IReadOnlyList<BatchItem>> CompleteJsonBatchAsync(IReadOnlyList<BatchRequest> requests,
        CancellationToken cancellationToken = default)
    {
        var (poll, timeout) = Batches.Timing();
        var schemaName = requests.Count > 0 ? requests[0].SchemaName : "";
        Console.Error.WriteLine($"openai {model} -> batch of {requests.Count} ({schemaName})");
        var jsonl = string.Join("\n", requests.Select((r, i) => new JsonObject
        {
            ["custom_id"] = $"r{i}",
            ["method"] = "POST",
            ["url"] = "/v1/responses",
            ["body"] = new JsonObject
            {
                ["model"] = model,
                ["instructions"] = r.System,
                ["input"] = r.User,
                ["text"] = new JsonObject
                {
                    ["format"] = new JsonObject
                    {
                        ["type"] = "json_schema",
                        ["name"] = r.SchemaName,
                        ["schema"] = JsonNode.Parse(r.Schema.GetRawText()),
                        ["strict"] = true,
                    },
                },
            },
        }.ToJsonString()));
        var status = "";
        var found = await Telemetry.ObserveAsync("openai", model, "chat", $"batch:{schemaName}", async usage =>
        {
            OpenAIFile upload = (await _files.Value.UploadFileAsync(BinaryData.FromString(jsonl), "batch.jsonl", FileUploadPurpose.Batch)).Value;
            var body = new JsonObject { ["input_file_id"] = upload.Id, ["endpoint"] = "/v1/responses", ["completion_window"] = "24h" };
            var operation = await _batches.Value.CreateBatchAsync(BinaryContent.Create(BinaryData.FromString(body.ToJsonString())), waitUntilCompleted: false);
            var deadline = DateTime.UtcNow + timeout;
            JsonNode batch;
            while (true)
            {
                batch = JsonNode.Parse((await _batches.Value.GetBatchAsync(operation.BatchId, null)).GetRawResponse().Content.ToString())!;
                status = (string?)batch["status"] ?? "";
                if (status is "completed" or "failed" or "expired" or "cancelled") break;
                if (DateTime.UtcNow > deadline) throw new LlmException($"batch {operation.BatchId} did not finish in time", "timeout");
                await Task.Delay(poll, cancellationToken);
            }
            var results = new Dictionary<string, (JsonElement? Value, string? Error)>();
            long input = 0, output = 0, cached = 0;
            foreach (var fileId in new[] { (string?)batch["output_file_id"], (string?)batch["error_file_id"] })
            {
                if (string.IsNullOrEmpty(fileId)) continue;
                var content = (await _files.Value.DownloadFileAsync(fileId, cancellationToken)).Value.ToString();
                foreach (var line in content.Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
                {
                    var item = JsonNode.Parse(line)!;
                    var id = (string)item["custom_id"]!;
                    var responseBody = item["response"]?["body"];
                    if (item["error"] is not null || (int?)item["response"]?["status_code"] != 200 || responseBody is null)
                    {
                        results[id] = (null, "errored");
                        continue;
                    }
                    var u = responseBody["usage"];
                    input += (long?)u?["input_tokens"] ?? 0;
                    output += (long?)u?["output_tokens"] ?? 0;
                    cached += (long?)u?["input_tokens_details"]?["cached_tokens"] ?? 0;
                    var text = string.Concat((responseBody["output"]?.AsArray() ?? [])
                        .Where(o => (string?)o?["type"] == "message")
                        .SelectMany(o => o?["content"]?.AsArray() ?? [])
                        .Where(c => (string?)c?["type"] == "output_text")
                        .Select(c => (string?)c?["text"] ?? ""));
                    results[id] = Batches.Parse(text);
                }
            }
            usage.Set(input, output, cached);
            return results;
        });
        var fallback = status == "completed" ? "missing" : status;
        return requests.Select((r, i) => found.TryGetValue($"r{i}", out var v)
            ? new BatchItem(r.Id, v.Value, v.Error)
            : new BatchItem(r.Id, null, fallback)).ToList();
    }

    private readonly ResponsesClient _client =
        client ?? new ResponsesClient(Environment.GetEnvironmentVariable("OPENAI_API_KEY")
                                      ?? throw new InvalidOperationException("OPENAI_API_KEY is not set"));

    private readonly Lazy<EmbeddingClient> _embeddings = new(() => embeddingClient ?? new EmbeddingClient(
        Environment.GetEnvironmentVariable("EMBEDDING_MODEL") is { Length: > 0 } m ? m : LlmClients.DefaultOpenAIEmbeddingModel,
        Environment.GetEnvironmentVariable("OPENAI_API_KEY") ?? throw new InvalidOperationException("OPENAI_API_KEY is not set")));

    public async Task<IReadOnlyList<double[]>> EmbedAsync(IReadOnlyList<string> texts, CancellationToken cancellationToken = default)
    {
        var embeddingModel = Environment.GetEnvironmentVariable("EMBEDDING_MODEL") is { Length: > 0 } m ? m : LlmClients.DefaultOpenAIEmbeddingModel;
        var result = await Telemetry.ObserveAsync("openai", embeddingModel, "embeddings", null, async usage =>
        {
            OpenAIEmbeddingCollection r = (await _embeddings.Value.GenerateEmbeddingsAsync(texts, cancellationToken: cancellationToken)).Value;
            usage.Set(r.Usage?.InputTokenCount, 0);
            return r;
        });
        return result.OrderBy(e => e.Index).Select(e => e.ToFloats().ToArray().Select(f => (double)f).ToArray()).ToList();
    }

    public async Task<JsonElement> CompleteJsonAsync(string system, string user, string schemaName, JsonElement schema,
        CancellationToken cancellationToken = default)
    {
        Console.Error.WriteLine($"openai {model} -> {schemaName}");
        var options = new CreateResponseOptions(model, [ResponseItem.CreateUserMessageItem(user)])
        {
            Instructions = system,
            TextOptions = new ResponseTextOptions
            {
                TextFormat = ResponseTextFormat.CreateJsonSchemaFormat(
                    schemaName, BinaryData.FromString(schema.GetRawText()), jsonSchemaIsStrict: true),
            },
        };
        ResponseResult response = await Telemetry.ObserveAsync("openai", model, "chat", schemaName, async usage =>
        {
            ResponseResult r = await _client.CreateResponseAsync(options, cancellationToken);
            SetUsage(usage, r.Usage);
            return r;
        });
        var text = response.GetOutputText();
        if (string.IsNullOrEmpty(text)) throw new LlmException($"{schemaName}: empty output (status={response.Status})");
        return JsonDocument.Parse(text).RootElement.Clone();
    }

    public async Task<Turn> ChatAsync(string system, IReadOnlyList<ChatMessage> messages, IReadOnlyList<ToolDefinition>? tools = null,
        CancellationToken cancellationToken = default)
    {
        Console.Error.WriteLine($"openai {model} -> chat ({messages.Count} messages)");
        var options = new CreateResponseOptions(model, ToOpenAI(messages)) { Instructions = system };
        foreach (var tool in tools ?? Array.Empty<ToolDefinition>())
        {
            options.Tools.Add(ResponseTool.CreateFunctionTool(
                tool.Name, BinaryData.FromString(tool.InputSchema.GetRawText()), strictModeEnabled: true, tool.Description));
        }

        ResponseResult response = await Telemetry.ObserveAsync("openai", model, "chat", null, async usage =>
        {
            ResponseResult r = await _client.CreateResponseAsync(options, cancellationToken);
            SetUsage(usage, r.Usage);
            return r;
        });
        var calls = response.OutputItems.OfType<FunctionCallResponseItem>()
            .Select(item => new ToolCall(item.CallId, item.FunctionName,
                JsonDocument.Parse(item.FunctionArguments.ToString()).RootElement.Clone()))
            .ToList();
        var text = response.GetOutputText();
        return new Turn(string.IsNullOrEmpty(text) ? null : text, calls);
    }

    public IAsyncEnumerable<string> StreamTextAsync(string system, IReadOnlyList<ChatMessage> messages,
        CancellationToken cancellationToken = default)
    {
        Console.Error.WriteLine($"openai {model} -> stream ({messages.Count} messages)");
        var options = new CreateResponseOptions(model, ToOpenAI(messages)) { Instructions = system, StreamingEnabled = true };
        return Telemetry.ObserveStreamAsync("openai", model, (usage, ct) => Deltas(options, usage, ct), cancellationToken);
    }

    private async IAsyncEnumerable<string> Deltas(CreateResponseOptions options, Usage usage,
        [EnumeratorCancellation] CancellationToken cancellationToken)
    {
        await foreach (var update in await _client.CreateResponseStreamingAsync(options, cancellationToken))
        {
            if (update is StreamingResponseOutputTextDeltaUpdate delta) yield return delta.Delta;
            else if (update is StreamingResponseCompletedUpdate completed)
                SetUsage(usage, completed.Response.Usage);
        }
    }

    /// <summary>OpenAI caches long prompt prefixes automatically; cached tokens are part of the input count.</summary>
    private static void SetUsage(Usage usage, ResponseTokenUsage? u) =>
        usage.Set(u?.InputTokenCount, u?.OutputTokenCount, u?.InputTokenDetails?.CachedTokenCount);

    /// <summary>Neutral messages -> Responses API items (function_call / function_call_output).</summary>
    private static List<ResponseItem> ToOpenAI(IReadOnlyList<ChatMessage> messages)
    {
        var items = new List<ResponseItem>();
        foreach (var message in messages)
        {
            if (message.Role == "tool")
            {
                items.Add(ResponseItem.CreateFunctionCallOutputItem(message.ToolCallId!, message.Content ?? ""));
            }
            else if (message.ToolCalls is { Count: > 0 } calls)
            {
                if (!string.IsNullOrEmpty(message.Content)) items.Add(ResponseItem.CreateAssistantMessageItem(message.Content));
                items.AddRange(calls.Select(c =>
                    (ResponseItem)ResponseItem.CreateFunctionCallItem(c.Id, c.Name, BinaryData.FromString(c.Arguments.GetRawText()))));
            }
            else if (message.Role == "assistant") items.Add(ResponseItem.CreateAssistantMessageItem(message.Content ?? ""));
            else items.Add(ResponseItem.CreateUserMessageItem(message.Content ?? ""));
        }
        return items;
    }
}
