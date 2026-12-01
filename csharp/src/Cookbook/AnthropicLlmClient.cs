using System.Runtime.CompilerServices;
using System.Text.Json;
using Anthropic;
using Anthropic.Models.Messages;

namespace Cookbook;

/// <summary>Claude via the Messages API with native structured outputs (OutputConfig.Format).</summary>
public sealed class AnthropicLlmClient(string model, AnthropicClient? client = null, long maxTokens = 8192) : ILlmClient
{
    private readonly AnthropicClient _client = client ?? new AnthropicClient(); // reads ANTHROPIC_API_KEY

    /// <summary>Anthropic has no embeddings API; the factory pairs it with another embedder.</summary>
    public Task<IReadOnlyList<double[]>> EmbedAsync(IReadOnlyList<string> texts, CancellationToken cancellationToken = default) =>
        throw new LlmException("Anthropic has no embeddings API: set EMBEDDING_PROVIDER=openai, ollama or hash", "embeddings_unsupported");

    public async Task<JsonElement> CompleteJsonAsync(string system, string user, string schemaName, JsonElement schema,
        CancellationToken cancellationToken = default)
    {
        Console.Error.WriteLine($"anthropic {model} -> {schemaName}");
        var schemaProperties = schema.EnumerateObject().ToDictionary(p => p.Name, p => p.Value.Clone());

        var response = await Telemetry.ObserveAsync("anthropic", model, "chat", schemaName, async usage =>
        {
            var r = await _client.Messages.Create(new MessageCreateParams
            {
                Model = model,
                MaxTokens = maxTokens,
                System = system,
                Messages = [new UserMessageParam { Content = user }],
                OutputConfig = new OutputConfig { Format = new JsonOutputFormat { Schema = schemaProperties } },
                CacheControl = Cache(),
            }, cancellationToken);
            SetUsage(usage, r.Usage);
            return r;
        });

        string? stopReason = response.StopReason; // raw API value, e.g. "end_turn"
        if (stopReason is "max_tokens" or "refusal") throw new LlmException($"{schemaName}: stop_reason={stopReason}", stopReason);

        var text = response.Content.Select(block => block.Value).OfType<TextBlock>().FirstOrDefault()
                   ?? throw new LlmException($"{schemaName}: no text block in response");
        return JsonDocument.Parse(text.Text).RootElement.Clone();
    }

    public async Task<Turn> ChatAsync(string system, IReadOnlyList<ChatMessage> messages, IReadOnlyList<ToolDefinition>? tools = null,
        CancellationToken cancellationToken = default)
    {
        Console.Error.WriteLine($"anthropic {model} -> chat ({messages.Count} messages)");
        var response = await Telemetry.ObserveAsync("anthropic", model, "chat", null, async usage =>
        {
            var r = await _client.Messages.Create(new MessageCreateParams
            {
                Model = model,
                MaxTokens = maxTokens,
                System = system,
                Messages = ToAnthropic(messages),
                Tools = tools?.Select(t => (ToolUnion)Tool.FromRawUnchecked(new Dictionary<string, JsonElement>
                {
                    ["name"] = JsonSerializer.SerializeToElement(t.Name),
                    ["description"] = JsonSerializer.SerializeToElement(t.Description),
                    ["input_schema"] = t.InputSchema,
                })).ToList(),
                CacheControl = Cache(),
            }, cancellationToken);
            SetUsage(usage, r.Usage);
            return r;
        });

        string? stopReason = response.StopReason;
        if (stopReason is "max_tokens" or "refusal") throw new LlmException($"chat: stop_reason={stopReason}", stopReason);

        var texts = new List<string>();
        var calls = new List<ToolCall>();
        foreach (var block in response.Content)
        {
            if (block.TryPickText(out var text)) texts.Add(text.Text);
            else if (block.TryPickToolUse(out var toolUse))
                calls.Add(new ToolCall(toolUse.ID, toolUse.Name, JsonSerializer.SerializeToElement(toolUse.Input)));
        }
        return new Turn(texts.Count > 0 ? string.Concat(texts) : null, calls);
    }

    /// <summary>Message Batches API: one batch, polled until it has ended, results matched by custom_id (r0, r1, ...).</summary>
    public async Task<IReadOnlyList<BatchItem>> CompleteJsonBatchAsync(IReadOnlyList<BatchRequest> requests,
        CancellationToken cancellationToken = default)
    {
        var (poll, timeout) = Batches.Timing();
        var schemaName = requests.Count > 0 ? requests[0].SchemaName : "";
        Console.Error.WriteLine($"anthropic {model} -> batch of {requests.Count} ({schemaName})");
        var found = await Telemetry.ObserveAsync("anthropic", model, "chat", $"batch:{schemaName}", async usage =>
        {
            var batch = await _client.Messages.Batches.Create(new Anthropic.Models.Messages.Batches.BatchCreateParams
            {
                Requests = requests.Select((r, i) => new Anthropic.Models.Messages.Batches.Request
                {
                    CustomID = $"r{i}",
                    Params = new Anthropic.Models.Messages.Batches.Params
                    {
                        Model = model,
                        MaxTokens = maxTokens,
                        System = r.System,
                        Messages = [new UserMessageParam { Content = r.User }],
                        OutputConfig = new OutputConfig
                        {
                            Format = new JsonOutputFormat { Schema = r.Schema.EnumerateObject().ToDictionary(p => p.Name, p => p.Value.Clone()) },
                        },
                        CacheControl = Cache(),
                    },
                }).ToList(),
            }, cancellationToken);
            var deadline = DateTime.UtcNow + timeout;
            while ((string)batch.ProcessingStatus != "ended")
            {
                if (DateTime.UtcNow > deadline) throw new LlmException($"batch {batch.ID} did not end in time", "timeout");
                await Task.Delay(poll, cancellationToken);
                batch = await _client.Messages.Batches.Retrieve(batch.ID, cancellationToken: cancellationToken);
            }
            var results = new Dictionary<string, (JsonElement? Value, string? Error)>();
            long input = 0, output = 0, read = 0, write = 0;
            await foreach (var item in _client.Messages.Batches.ResultsStreaming(batch.ID, cancellationToken: cancellationToken))
            {
                if (!item.Result.TryPickSucceeded(out var ok))
                {
                    results[item.CustomID] = (null, item.Result.TryPickErrored(out _) ? "errored"
                        : item.Result.TryPickExpired(out _) ? "expired" : "canceled");
                    continue;
                }
                var u = ok.Message.Usage;
                long r0 = u.CacheReadInputTokens ?? 0, w0 = u.CacheCreationInputTokens ?? 0;
                (input, output, read, write) = (input + u.InputTokens + r0 + w0, output + u.OutputTokens, read + r0, write + w0);
                var text = ok.Message.Content.Select(block => block.Value).OfType<TextBlock>().FirstOrDefault()?.Text;
                results[item.CustomID] = Batches.Parse(text);
            }
            usage.Set(input, output, read, write);
            return results;
        });
        return requests.Select((r, i) => found.TryGetValue($"r{i}", out var v)
            ? new BatchItem(r.Id, v.Value, v.Error)
            : new BatchItem(r.Id, null, "missing")).ToList();
    }

    public IAsyncEnumerable<string> StreamTextAsync(string system, IReadOnlyList<ChatMessage> messages,
        CancellationToken cancellationToken = default)
    {
        Console.Error.WriteLine($"anthropic {model} -> stream ({messages.Count} messages)");
        var parameters = new MessageCreateParams
        {
            Model = model,
            MaxTokens = maxTokens,
            System = system,
            Messages = ToAnthropic(messages),
            CacheControl = Cache(),
        };
        return Telemetry.ObserveStreamAsync("anthropic", model, (usage, ct) => Deltas(parameters, usage, ct), cancellationToken);
    }

    private async IAsyncEnumerable<string> Deltas(MessageCreateParams parameters, Usage usage,
        [EnumeratorCancellation] CancellationToken cancellationToken)
    {
        Anthropic.Models.Messages.Usage? first = null;
        await foreach (var e in _client.Messages.CreateStreaming(parameters, cancellationToken))
        {
            if (e.TryPickStart(out var start)) first = start.Message.Usage;
            else if (e.TryPickContentBlockDelta(out var block) && block.Delta.TryPickText(out var text)) yield return text.Text;
            else if (e.TryPickDelta(out var delta) && first is not null)
            {
                long read = first.CacheReadInputTokens ?? 0, write = first.CacheCreationInputTokens ?? 0;
                usage.Set(first.InputTokens + read + write, delta.Usage.OutputTokens, read, write);
            }
        }
    }

    /// <summary>
    /// Automatic caching: one top-level marker, the API caches up to the last cacheable block and moves it forward as
    /// the conversation grows. Prompts below the model's minimum (e.g. 512 tokens) are simply not cached.
    /// </summary>
    private static CacheControlEphemeral? Cache() => LlmClients.PromptCacheEnabled ? new CacheControlEphemeral() : null;

    /// <summary>Anthropic's input_tokens excludes cache reads and writes; the neutral total includes them.</summary>
    private static void SetUsage(Usage usage, Anthropic.Models.Messages.Usage u)
    {
        long read = u.CacheReadInputTokens ?? 0, write = u.CacheCreationInputTokens ?? 0;
        usage.Set(u.InputTokens + read + write, u.OutputTokens, read, write);
    }

    /// <summary>Neutral messages -> Anthropic: tool calls become tool_use blocks, consecutive tool results share one user turn.</summary>
    private static List<MessageParam> ToAnthropic(IReadOnlyList<ChatMessage> messages)
    {
        var result = new List<MessageParam>();
        var toolResults = new List<ContentBlockParam>();

        void FlushToolResults()
        {
            if (toolResults.Count == 0) return;
            result.Add(new UserMessageParam(toolResults.ToList()));
            toolResults.Clear();
        }

        foreach (var message in messages)
        {
            if (message.Role == "tool")
            {
                toolResults.Add(new ToolResultBlockParam(message.ToolCallId!) { Content = message.Content ?? "" });
                continue;
            }
            FlushToolResults();
            if (message.ToolCalls is { Count: > 0 } calls)
            {
                var blocks = new List<ContentBlockParam>();
                if (!string.IsNullOrEmpty(message.Content)) blocks.Add(new TextBlockParam(message.Content));
                blocks.AddRange(calls.Select(c => (ContentBlockParam)new ToolUseBlockParam
                {
                    ID = c.Id,
                    Name = c.Name,
                    Input = c.Arguments.EnumerateObject().ToDictionary(p => p.Name, p => p.Value.Clone()),
                }));
                result.Add(new AssistantMessageParam(blocks));
            }
            else if (message.Role == "assistant") result.Add(new AssistantMessageParam(message.Content ?? ""));
            else result.Add(new UserMessageParam(message.Content ?? ""));
        }
        FlushToolResults();
        return result;
    }
}
