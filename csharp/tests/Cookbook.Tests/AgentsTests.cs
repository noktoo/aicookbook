// Agent runtime details the fixtures do not show directly: context isolation and the shared tool budget.
using System.Text.Json.Nodes;
using Cookbook;
using Cookbook.Workflows;
using Xunit;

public class AgentsTests
{
    [Fact]
    public async Task SubagentSeesOnlyItsTask()
    {
        var recipe = new Recipe("agents/multi-agent");
        var fixture = recipe.Cases().Single(c => c.Id == "research-refund-draft-review");
        var llm = new MockLlmClient(fixture.Mock);
        await Registry.Workflows["agent-multi-agent"](llm, fixture.Input, CancellationToken.None);
        var task = (string)fixture.Mock["chat"]![0]!["tool_calls"]![0]!["arguments"]!["task"]!;
        var researcher = Assert.Single(llm.ChatCalls[1]);
        Assert.Equal(task, researcher.Content);
        var back = llm.ChatCalls[4][^1];
        Assert.Equal("tool", back.Role);
        Assert.DoesNotContain("check_payment_gateway", back.Content);
    }

    [Fact]
    public async Task EnforcesTheToolBudget()
    {
        var fixture = new Recipe("agents/harness").Cases().Single(c => c.Id == "invented-refund-id-is-rejected");
        var calls = new JsonArray();
        for (var i = 0; i < 25; i++)
            calls.Add(new JsonObject { ["id"] = $"c{i}", ["name"] = "list_files", ["arguments"] = new JsonObject { ["pattern"] = null } });
        var original = fixture.Mock["chat"]!.AsArray();
        var mock = new JsonObject
        {
            ["chat"] = new JsonArray(new JsonObject { ["text"] = null, ["tool_calls"] = calls }, original[^1]!.DeepClone()),
        };
        var result = (await Registry.Workflows["agent-harness"](new MockLlmClient(mock), fixture.Input, CancellationToken.None))!;
        for (var i = 0; i < 25; i++) Assert.Equal(i < 20 ? "executed" : "blocked", (string)result["tool_calls"]![i]!["decision"]!);
        Assert.Equal("tool call budget of 20 exhausted; finish now", (string)result["tool_calls"]![20]!["result"]!["error"]!);
        Assert.Equal("finished", (string)result["status"]!);
    }
}
