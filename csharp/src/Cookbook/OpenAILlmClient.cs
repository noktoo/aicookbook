using System.Runtime.CompilerServices;
using System.Text.Json;
using OpenAI.Embeddings;
using OpenAI.Responses;

namespace Cookbook;

/// <summary>OpenAI via the Responses API with strict JSON schema output.</summary>
public sealed class OpenAILlmClient(string model, ResponsesClient? client = null, EmbeddingClient? embeddingClient = null) : ILlmClient
{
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
