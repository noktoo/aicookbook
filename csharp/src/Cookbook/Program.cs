// Run a recipe against a real provider.
//   dotnet run --project src/Cookbook -- 01-prompt-chaining
//   dotnet run --project src/Cookbook -- 02-routing '{"user_input": "Move my 1:1 to Friday"}'
//   LLM_PROVIDER=openai dotnet run --project src/Cookbook -- 03-parallelization
//   dotnet run --project src/Cookbook -- eval-routing-accuracy        # runs the golden set
//   dotnet run --project src/Cookbook -- mcp-server                   # MCP support server over stdio
//   dotnet run --project src/Cookbook -- serve                        # HTTP API for the UI (PORT, LLM_PROVIDER=mock)
using System.Text.Json;
using System.Text.Json.Nodes;
using Cookbook;
using Cookbook.Workflows;

if (args is ["serve", ..])
{
    await Server.RunAsync();
    return 0;
}

if (args is ["mcp-server", ..])
{
    await Cookbook.Mcp.SupportServer.RunStdioAsync(args[1..]);
    return 0;
}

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
else if (args[0].StartsWith("eval-", StringComparison.Ordinal))
{
    input = new JsonObject(); // evals default to their golden set
}
else
{
    input = (JsonObject)new Recipe(Registry.RecipePath(args[0])).Cases()[0].Input.DeepClone();
    input.Remove("today"); // live runs use the real date
}

var meter = new UsageMeter();
Telemetry.AddListener(meter.Record);
var result = await workflow(LlmClients.Create(), input, CancellationToken.None);
Console.WriteLine(result?.ToJsonString(Json.Options));
// Usage and estimated cost on stderr, so stdout stays pure JSON
Console.Error.WriteLine(JsonSerializer.Serialize(new { usage = meter.Summary() }, Json.Options));
return 0;
