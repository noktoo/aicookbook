using System.Text.Json;
using Anthropic;
using Anthropic.Models.Messages;

namespace Cookbook;

/// <summary>Claude via the Messages API with native structured outputs (OutputConfig.Format).</summary>
public sealed class AnthropicLlmClient(string model, AnthropicClient? client = null, long maxTokens = 8192) : ILlmClient
{
    private readonly AnthropicClient _client = client ?? new AnthropicClient(); // reads ANTHROPIC_API_KEY

    public async Task<JsonElement> CompleteJsonAsync(string system, string user, string schemaName, JsonElement schema,
        CancellationToken cancellationToken = default)
    {
        Console.Error.WriteLine($"anthropic {model} -> {schemaName}");
        var schemaProperties = schema.EnumerateObject().ToDictionary(p => p.Name, p => p.Value.Clone());

        var response = await _client.Messages.Create(new MessageCreateParams
        {
            Model = model,
            MaxTokens = maxTokens,
            System = system,
            Messages = [new UserMessageParam { Content = user }],
            OutputConfig = new OutputConfig { Format = new JsonOutputFormat { Schema = schemaProperties } },
        }, cancellationToken);

        string? stopReason = response.StopReason; // raw API value, e.g. "end_turn"
        if (stopReason is "max_tokens" or "refusal") throw new LlmException($"{schemaName}: stop_reason={stopReason}");

        var text = response.Content.Select(block => block.Value).OfType<TextBlock>().FirstOrDefault()
                   ?? throw new LlmException($"{schemaName}: no text block in response");
        return JsonDocument.Parse(text.Text).RootElement.Clone();
    }
}
