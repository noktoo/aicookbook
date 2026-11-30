using System.Text.Json;
using OpenAI.Responses;

namespace Cookbook;

/// <summary>OpenAI via the Responses API with strict JSON schema output.</summary>
public sealed class OpenAILlmClient(string model, ResponsesClient? client = null) : ILlmClient
{
    private readonly ResponsesClient _client =
        client ?? new ResponsesClient(Environment.GetEnvironmentVariable("OPENAI_API_KEY")
                                      ?? throw new InvalidOperationException("OPENAI_API_KEY is not set"));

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
        ResponseResult response = await _client.CreateResponseAsync(options, cancellationToken);
        var text = response.GetOutputText();
        if (string.IsNullOrEmpty(text)) throw new LlmException($"{schemaName}: empty output (status={response.Status})");
        return JsonDocument.Parse(text).RootElement.Clone();
    }
}
