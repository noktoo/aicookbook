// The web research tools against the shared tool fixtures (offline snapshot backend).
using System.Text.Json;
using System.Text.Json.Nodes;
using Cookbook;
using Cookbook.Context;
using Xunit;

public class WebResearchTests
{
    private static readonly IReadOnlyList<JsonObject> Cases =
        new Recipe("context/web-research").ReadAsset<List<JsonObject>>("fixtures/tools.json");

    public static TheoryData<string> CaseIds()
    {
        var data = new TheoryData<string>();
        foreach (var c in Cases) data.Add((string)c["id"]!);
        return data;
    }

    [Theory]
    [MemberData(nameof(CaseIds))]
    public async Task ToolCase(string id)
    {
        var c = Cases.Single(x => (string)x["id"]! == id);
        if ((string)c["tool"]! == "html_to_text")
        {
            Assert.Equal((string)c["expect"]!, WebText.HtmlToText((string)c["arguments"]!["html"]!));
            return;
        }
        var (result, _) = await new Research(new OfflineWeb()).ExecuteAsync((string)c["tool"]!, JsonSerializer.SerializeToElement(c["arguments"]));
        var actual = JsonNode.Parse(result.ToJsonString());
        Assert.True(JsonNode.DeepEquals(c["expect"], actual), $"expected {c["expect"]!.ToJsonString()}\n  actual {actual!.ToJsonString()}");
    }
}
