// The HTTP server against the shared contract: listing, runs, errors and Server-Sent Events.
using System.Net;
using System.Text;
using System.Text.Json.Nodes;
using Cookbook;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.Extensions.DependencyInjection;
using Xunit;

public class ServerTests
{
    private static async Task<(WebApplication App, HttpClient Http)> StartAsync(Func<string, ILlmClient> factory, ServerOptions? options = null)
    {
        var app = Server.Build(factory, "http://127.0.0.1:0", options ?? new ServerOptions());
        await app.StartAsync();
        var address = app.Services.GetRequiredService<IServer>().Features.Get<IServerAddressesFeature>()!.Addresses.First();
        return (app, new HttpClient { BaseAddress = new Uri(address) });
    }

    private static StringContent Body(string json) => new(json, Encoding.UTF8, "application/json");

    [Fact]
    public async Task ListsRecipesRunsOneAndMapsErrors()
    {
        var parallelization = new Recipe("workflows/03-parallelization").Cases()[0];
        var (app, http) = await StartAsync(_ => new MockLlmClient((JsonObject)parallelization.Mock.DeepClone()));
        await using (app)
        {
            var recipes = JsonNode.Parse(await http.GetStringAsync("/api/recipes"))!.AsArray();
            Assert.Equal("01-prompt-chaining", (string?)recipes[0]!["id"]);
            Assert.Equal(new[] { "bb-08-streaming" }, recipes.Where(r => (bool)r!["streams"]!).Select(r => (string)r!["id"]!));

            var run = await http.PostAsync("/api/recipes/03-parallelization/run", Body(parallelization.Input.ToJsonString()));
            Assert.Equal(HttpStatusCode.OK, run.StatusCode);
            Assert.True((bool)JsonNode.Parse(await run.Content.ReadAsStringAsync())!["valid"]!);

            Assert.Equal(HttpStatusCode.BadRequest, (await http.PostAsync("/api/recipes/03-parallelization/run", Body("{"))).StatusCode);
            Assert.Equal(HttpStatusCode.NotFound, (await http.PostAsync("/api/recipes/99-nope/run", Body("{}"))).StatusCode);
        }
    }

    [Fact]
    public async Task StreamsDeltasThenDone()
    {
        var (app, http) = await StartAsync(_ => new MockLlmClient(JsonNode.Parse("""{"stream": [["Hel", "lo"]]}""")!.AsObject()));
        await using (app)
        {
            var response = await http.PostAsync("/api/recipes/bb-08-streaming/stream", Body("""{"prompt": "hi"}"""));
            Assert.Equal(HttpStatusCode.OK, response.StatusCode);
            Assert.Equal("text/event-stream", response.Content.Headers.ContentType!.MediaType);
            Assert.Equal(
                "event: delta\ndata: {\"text\":\"Hel\"}\n\nevent: delta\ndata: {\"text\":\"lo\"}\n\n"
                + "event: done\ndata: {\"result\":{\"answer\":\"Hello\",\"chunks\":2}}\n\n",
                await response.Content.ReadAsStringAsync());
        }
    }

    [Fact]
    public async Task ProviderErrorBeforeTheFirstDeltaIsA502()
    {
        var (app, http) = await StartAsync(_ => new MockLlmClient(JsonNode.Parse("""{"stream": [{"$error": "overloaded"}]}""")!.AsObject()));
        await using (app)
        {
            var response = await http.PostAsync("/api/recipes/bb-08-streaming/stream", Body("""{"prompt": "hi"}"""));
            Assert.Equal(HttpStatusCode.BadGateway, response.StatusCode);
        }
    }

    [Fact]
    public async Task RequiresTheBearerTokenWhenApiTokenIsSet()
    {
        var (app, http) = await StartAsync(_ => new MockLlmClient([]), new ServerOptions(Token: "s3cret"));
        await using (app)
        {
            var denied = await http.GetAsync("/api/recipes");
            Assert.Equal(HttpStatusCode.Unauthorized, denied.StatusCode);
            Assert.Equal("Bearer", denied.Headers.WwwAuthenticate.ToString());
            http.DefaultRequestHeaders.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", "s3cret");
            Assert.Equal(HttpStatusCode.OK, (await http.GetAsync("/api/recipes")).StatusCode);
        }
    }

    [Fact]
    public async Task LimitsPostsPerClientAndMinute()
    {
        var parallelization = new Recipe("workflows/03-parallelization").Cases()[0];
        var (app, http) = await StartAsync(_ => new MockLlmClient((JsonObject)parallelization.Mock.DeepClone()), new ServerOptions(PerMinute: 2));
        await using (app)
        {
            HttpResponseMessage last = null!;
            for (var i = 0; i < 3; i++)
                last = await http.PostAsync("/api/recipes/03-parallelization/run", Body(parallelization.Input.ToJsonString()));
            Assert.Equal((HttpStatusCode)429, last.StatusCode);
            Assert.True(last.Headers.RetryAfter is not null);
            Assert.Equal(HttpStatusCode.OK, (await http.GetAsync("/api/recipes")).StatusCode);
        }
    }
}
