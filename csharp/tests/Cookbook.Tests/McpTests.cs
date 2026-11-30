// The support server, tested through a real MCP client connection (in-process through pipes).
using System.Text.Json;
using System.Text.Json.Nodes;
using Cookbook;
using Cookbook.Mcp;
using ModelContextProtocol.Client;
using ModelContextProtocol.Protocol;
using Xunit;

public class McpTests
{
    private static readonly IReadOnlyList<JsonObject> Cases =
        new Recipe("mcp/support-server").ReadAsset<List<JsonObject>>("fixtures/cases.json");

    public static TheoryData<string> CaseIds()
    {
        var data = new TheoryData<string>();
        foreach (var c in Cases) data.Add((string)c["id"]!);
        return data;
    }

    [Theory]
    [MemberData(nameof(CaseIds))]
    public async Task SupportServerCase(string id)
    {
        var testCase = Cases.Single(c => (string)c["id"]! == id);
        var (client, server) = await SupportServer.ConnectInProcessAsync();
        await using var _ = server;
        await using var __ = client;

        if (testCase["list_tools"] is JsonArray expectedNames)
        {
            var tools = await client.ListToolsAsync();
            Assert.Equal(expectedNames.Select(n => (string)n!), tools.Select(t => t.Name).Order(StringComparer.Ordinal));
            Assert.All(tools, t => Assert.True(t.JsonSchema.GetProperty("required").GetArrayLength() > 0));
        }
        else
        {
            var call = testCase["call"]!.AsObject();
            var arguments = call["arguments"]!.AsObject().ToDictionary(p => p.Key, p => (object?)p.Value!.GetValue<string>());
            var result = await client.CallToolAsync((string)call["tool"]!, arguments);
            var text = result.Content.OfType<TextContentBlock>().First().Text;
            Assert.True(JsonNode.DeepEquals(testCase["expect"], JsonNode.Parse(text)), text);
        }
    }

    [Fact]
    public void StrictSchemaNormalisesSdkOutput()
    {
        var schema = JsonDocument.Parse("""{"type":"object","properties":{"order_id":{"type":"string","title":"x"}}}""").RootElement;
        Assert.Equal("""{"type":"object","properties":{"order_id":{"type":"string"}},"required":["order_id"],"additionalProperties":false}""",
            Agent.StrictSchema(schema).GetRawText());
    }
}
