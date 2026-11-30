// Run a recipe against a real provider.
//   dotnet run --project src/Cookbook -- 01-prompt-chaining
//   dotnet run --project src/Cookbook -- 02-routing '{"user_input": "Move my 1:1 to Friday"}'
//   LLM_PROVIDER=openai dotnet run --project src/Cookbook -- 03-parallelization
using System.Text.Json;
using System.Text.Json.Nodes;
using Cookbook;
using Cookbook.Workflows;

if (args.Length == 0 || !Registry.Workflows.TryGetValue(args[0], out var workflow))
{
    Console.Error.WriteLine($"usage: cookbook <{string.Join("|", Registry.Workflows.Keys)}> [input-json]");
    return 1;
}

JsonObject input;
if (args.Length > 1)
{
    input = JsonNode.Parse(args[1])!.AsObject();
}
else
{
    input = (JsonObject)new Recipe($"workflows/{args[0]}").Cases()[0].Input.DeepClone();
    input.Remove("today"); // live runs use the real date
}

var result = await workflow(LlmClients.Create(), input, CancellationToken.None);
Console.WriteLine(result?.ToJsonString(Json.Options));
return 0;
