// Checks the exact HTTP requests the Ollama adapter sends, without a running Ollama.
using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Cookbook;
using Xunit;

public class OllamaTests
{
    private sealed class FakeOllama(string responseBody, HttpStatusCode status = HttpStatusCode.OK) : HttpMessageHandler
    {
        public List<(string Path, JsonNode Body)> Seen { get; } = [];

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Seen.Add((request.RequestUri!.AbsolutePath, JsonNode.Parse(await request.Content!.ReadAsStringAsync(cancellationToken))!));
            return new HttpResponseMessage(status) { Content = new StringContent(responseBody, Encoding.UTF8, "application/json") };
        }
    }

    private static readonly JsonElement Schema = JsonDocument.Parse(
        """{"type":"object","properties":{"ok":{"type":"boolean","description":"ok"}},"required":["ok"],"additionalProperties":false}""").RootElement;

    private static void AssertJson(string expected, JsonNode? actual) =>
        Assert.True(JsonNode.DeepEquals(JsonNode.Parse(expected), JsonNode.Parse(actual!.ToJsonString())),
            $"expected {expected}\n  actual {actual!.ToJsonString()}");

    [Fact]
    public async Task UsesNativeChatWithFormatSchema()
    {
        var fake = new FakeOllama("""{"model":"qwen3:8b","message":{"role":"assistant","content":"{\"ok\": true}"},"done":true,"done_reason":"stop"}""");
        var llm = new OllamaLlmClient("qwen3:8b", "http://ollama.test", new HttpClient(fake));
        var result = await llm.CompleteJsonAsync("sys", "hello", "probe", Schema);
        Assert.True(result.GetProperty("ok").GetBoolean());
        Assert.Equal("/api/chat", fake.Seen[0].Path);
        AssertJson("""{"model":"qwen3:8b","stream":false,"format":""" + Schema.GetRawText()
            + ""","messages":[{"role":"system","content":"sys"},{"role":"user","content":"hello"}]}""", fake.Seen[0].Body);
    }

    [Fact]
    public async Task ChatMapsToolsAndToolResults()
    {
        var fake = new FakeOllama("""{"model":"qwen3:8b","done":true,"done_reason":"stop","message":{"role":"assistant","content":"", "tool_calls":[{"function":{"name":"get_order_status","arguments":{"order_id":"A-1002"}}}]}}""");
        var llm = new OllamaLlmClient("qwen3:8b", "ollama.test:11434", new HttpClient(fake)); // OLLAMA_HOST may come without a scheme
        var inputSchema = JsonDocument.Parse("""{"type":"object","properties":{"order_id":{"type":"string"}},"required":["order_id"],"additionalProperties":false}""").RootElement;
        var tools = new[] { new ToolDefinition("get_order_status", "Look up an order", inputSchema) };
        var call = new ToolCall("call_1", "get_order_status", JsonDocument.Parse("""{"order_id":"A-1001"}""").RootElement);
        var conversation = new[]
        {
            ChatMessage.User("Where is A-1001?"),
            ChatMessage.AssistantToolCalls(null, [call]),
            ChatMessage.ToolResult("call_1", """{"status":"shipped"}"""),
        };

        var turn = await llm.ChatAsync("sys", conversation, tools);

        Assert.Null(turn.Text);
        var made = Assert.Single(turn.ToolCalls);
        Assert.Equal(("ollama_call_1", "get_order_status", "A-1002"),
            (made.Id, made.Name, made.Arguments.GetProperty("order_id").GetString()));
        Assert.Equal("/api/chat", fake.Seen[0].Path);
        var body = fake.Seen[0].Body;
        AssertJson("""[{"type":"function","function":{"name":"get_order_status","description":"Look up an order","parameters":"""
            + inputSchema.GetRawText() + "}}]", body["tools"]);
        AssertJson("""[{"role":"system","content":"sys"},{"role":"user","content":"Where is A-1001?"}, {"role":"assistant","content":"","tool_calls":[{"function":{"name":"get_order_status","arguments":{"order_id":"A-1001"}}}]}, {"role":"tool","content":"{\"status\":\"shipped\"}","tool_name":"get_order_status"}]""", body["messages"]);
    }

    [Fact]
    public async Task MissingModelIsAClearError()
    {
        var fake = new FakeOllama("""{"error":"model 'qwen3:8b' not found"}""", HttpStatusCode.NotFound);
        var llm = new OllamaLlmClient("qwen3:8b", "http://ollama.test", new HttpClient(fake));
        var error = await Assert.ThrowsAsync<LlmException>(() => llm.CompleteJsonAsync("sys", "hi", "probe", Schema));
        Assert.Equal("model_not_found", error.Code);
        Assert.Contains("ollama pull qwen3:8b", error.Message);
    }

    [Fact]
    public async Task StreamTextReadsNdjson()
    {
        var fake = new FakeOllama(
            "{\"message\":{\"role\":\"assistant\",\"content\":\"Hel\"},\"done\":false}\n" +
            "{\"message\":{\"role\":\"assistant\",\"content\":\"lo\"},\"done\":false}\n" +
            "{\"message\":{\"role\":\"assistant\",\"content\":\"\"},\"done\":true,\"prompt_eval_count\":4,\"eval_count\":2}\n");
        var llm = new OllamaLlmClient("qwen3:8b", "http://ollama.test", new HttpClient(fake));
        var deltas = new List<string>();
        await foreach (var delta in llm.StreamTextAsync("sys", [ChatMessage.User("hi")])) deltas.Add(delta);
        Assert.Equal(new[] { "Hel", "lo" }, deltas);
        AssertJson("""{"model":"qwen3:8b","stream":true,"messages":[{"role":"system","content":"sys"},{"role":"user","content":"hi"}]}""",
            fake.Seen[0].Body);
    }
}
