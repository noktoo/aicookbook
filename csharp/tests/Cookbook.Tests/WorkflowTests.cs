// Runs every shared fixture case against the C# implementation with the mock client.
using System.Text.Json;
using System.Text.Json.Nodes;
using Cookbook;
using Cookbook.Workflows;
using Xunit;

public class WorkflowTests
{
    public static TheoryData<string, string> Cases()
    {
        var data = new TheoryData<string, string>();
        foreach (var id in Registry.Workflows.Keys)
            foreach (var fixture in new Recipe(Registry.RecipePath(id)).Cases())
                data.Add(id, fixture.Id);
        return data;
    }

    [Theory]
    [MemberData(nameof(Cases))]
    public async Task FixtureCase(string recipeId, string caseId)
    {
        var fixture = new Recipe(Registry.RecipePath(recipeId)).Cases().Single(c => c.Id == caseId);
        var result = await Registry.Workflows[recipeId](new MockLlmClient(fixture.Mock), fixture.Input, CancellationToken.None);
        AssertSubset(fixture.Expect, result, "$");
    }

    [Fact]
    public async Task WorkerSeesPreviousSections()
    {
        var fixture = new Recipe("workflows/04-orchestrator-workers").Cases()[0];
        var llm = new MockLlmClient(fixture.Mock);
        await Registry.Workflows["04-orchestrator-workers"](llm, fixture.Input, CancellationToken.None);
        var workers = llm.Calls.Where(c => c.SchemaName == "section_content").ToList();
        Assert.Contains("This is the first section.", workers[0].User);
        Assert.Contains("=== Introduction ===", workers[1].User);
    }

    [Fact]
    public async Task GeneratorSeesPreviousFeedback()
    {
        var fixture = new Recipe("workflows/05-evaluator-optimizer").Cases()[0];
        var llm = new MockLlmClient(fixture.Mock);
        await Registry.Workflows["05-evaluator-optimizer"](llm, fixture.Input, CancellationToken.None);
        var generators = llm.Calls.Where(c => c.SchemaName == "draft").ToList();
        Assert.Contains("None yet.", generators[0].User);
        Assert.Contains(fixture.Mock["evaluation"]![0]!["feedback"]!.GetValue<string>(), generators[1].User);
    }

    [Fact]
    public async Task ToolsLoopReturnsToolResultsToTheModel()
    {
        var fixture = new Recipe("building-blocks/03-tools").Cases()[0];
        var llm = new MockLlmClient(fixture.Mock);
        await Registry.Workflows["bb-03-tools"](llm, fixture.Input, CancellationToken.None);
        var second = llm.ChatCalls[1];
        Assert.Equal(new[] { "user", "assistant", "tool" }, second.Select(m => m.Role));
        Assert.Equal("call_1", second[2].ToolCallId);
        Assert.Contains("shipped", second[2].Content);
    }

    [Fact]
    public void RenderFailsOnMissingVariable() =>
        Assert.Throws<KeyNotFoundException>(() => Recipe.Render("Hello {{name}}", new Dictionary<string, object>()));

    [Fact]
    public void TodayTextIsCultureIndependent() =>
        Assert.Equal("Monday, November 30, 2026", Recipe.TodayText(new DateTime(2026, 11, 30)));

    private static void AssertSubset(JsonNode? expected, JsonNode? actual, string path)
    {
        switch (expected)
        {
            case null:
                Assert.True(actual is null, $"{path}: expected null, got {actual?.ToJsonString()}");
                break;
            case JsonObject obj:
                var actualObj = Assert.IsType<JsonObject>(actual);
                foreach (var (key, value) in obj)
                {
                    Assert.True(actualObj.ContainsKey(key), $"{path}.{key}: missing");
                    AssertSubset(value, actualObj[key], $"{path}.{key}");
                }
                break;
            case JsonArray array:
                var actualArray = Assert.IsType<JsonArray>(actual);
                Assert.True(array.Count == actualArray.Count, $"{path}: expected {array.Count} items, got {actualArray.Count}");
                for (var i = 0; i < array.Count; i++) AssertSubset(array[i], actualArray[i], $"{path}[{i}]");
                break;
            default:
                // Compare scalars by value so 0.86 (double) equals 0.86 (decimal) and 60 equals 60.0
                Assert.True(actual is not null, $"{path}: expected {expected.ToJsonString()}, got null");
                var e = JsonSerializer.SerializeToElement(expected);
                var a = JsonSerializer.SerializeToElement(actual);
                if (e.ValueKind == JsonValueKind.Number)
                    Assert.True(e.GetDouble() == a.GetDouble(), $"{path}: expected {e}, got {a}");
                else
                    Assert.True(e.GetRawText() == a.GetRawText(), $"{path}: expected {e}, got {a}");
                break;
        }
    }
}
