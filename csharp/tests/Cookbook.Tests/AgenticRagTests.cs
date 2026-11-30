// The agentic-rag tools against the shared tool fixtures, plus the reminder flow.
using System.Text.Json;
using System.Text.Json.Nodes;
using Cookbook;
using Cookbook.Knowledge;
using Cookbook.Workflows;
using Xunit;

public class AgenticRagTests
{
    private static readonly Recipe Recipe = new("knowledge/agentic-rag");
    private static readonly IReadOnlyList<JsonObject> ToolCases = Recipe.ReadAsset<List<JsonObject>>("fixtures/tools.json");

    public static TheoryData<string> ToolCaseIds()
    {
        var data = new TheoryData<string>();
        foreach (var c in ToolCases) data.Add((string)c["id"]!);
        return data;
    }

    [Theory]
    [MemberData(nameof(ToolCaseIds))]
    public void ToolCase(string id)
    {
        var testCase = ToolCases.Single(c => (string)c["id"]! == id);
        var arguments = JsonSerializer.SerializeToElement(testCase["arguments"]);
        var result = AgenticRag.Tools().Execute((string)testCase["tool"]!, arguments);
        // Round-trip through text so numbers compare by value, not by CLR type
        var actual = JsonNode.Parse(result.ToJsonString());
        Assert.True(JsonNode.DeepEquals(testCase["expect"], actual),
            $"expected {testCase["expect"]!.ToJsonString()}\n  actual {actual!.ToJsonString()}");
    }

    [Fact]
    public async Task ProseAnswerTriggersTheReminder()
    {
        var fixture = Recipe.Cases().Single(c => c.Id == "prose-answer-gets-one-reminder");
        var llm = new MockLlmClient(fixture.Mock);
        await Registry.Workflows["kb-agentic-rag"](llm, fixture.Input, CancellationToken.None);
        var last = llm.ChatCalls[2][^1];
        Assert.Equal("user", last.Role);
        Assert.Equal(Recipe.Prompt("reminder"), last.Content);
    }
}
