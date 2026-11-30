// MCP support server: two read-only tools over local data. Spec: recipes/mcp/support-server
// Run over stdio:  dotnet run --project src/Cookbook -- mcp-server
using System.ComponentModel;
using System.IO.Pipelines;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using ModelContextProtocol.Client;
using ModelContextProtocol.Protocol;
using ModelContextProtocol.Server;

namespace Cookbook.Mcp;

internal sealed record SupportServerConfig(string Name, string Version, int MaxFaqResults, int MinTokenLength);
internal sealed record FaqEntry(string Question, string Answer);

[McpServerToolType]
public static partial class SupportTools
{
    private static readonly Recipe Recipe = new("mcp/support-server");
    private static SupportServerConfig Config => Recipe.Config<SupportServerConfig>();

    [GeneratedRegex("[a-z0-9]+")]
    private static partial Regex Word();

    private static HashSet<string> Tokens(string text) =>
        Word().Matches(text.ToLowerInvariant()).Select(m => m.Value).Where(t => t.Length >= Config.MinTokenLength).ToHashSet();

    // Results are one text block with JSON, so every client parses them the same way
    [McpServerTool(Name = "get_order_status"), Description("Look up the current status of an order by its ID (format like A-1001).")]
    public static string GetOrderStatus(string order_id)
    {
        var order = Recipe.ReadAsset<List<JsonObject>>("data/orders.json").FirstOrDefault(o => (string?)o["order_id"] == order_id);
        return (order ?? new JsonObject { ["error"] = $"order not found: {order_id}" }).ToJsonString();
    }

    [McpServerTool(Name = "search_faq"), Description("Search the shop FAQ (returns, shipping, payment, refunds, warranty).")]
    public static string SearchFaq(string query)
    {
        var queryTokens = Tokens(query);
        var results = Recipe.ReadAsset<List<FaqEntry>>("data/faq.json")
            .Select((entry, index) => (entry, index, score: queryTokens.Count(Tokens($"{entry.Question} {entry.Answer}").Contains)))
            .Where(s => s.score > 0)
            .OrderByDescending(s => s.score).ThenBy(s => s.index)
            .Take(Config.MaxFaqResults)
            .Select(s => s.entry)
            .ToList();
        return JsonSerializer.Serialize(new { results }, Json.Options);
    }

    internal static McpServerOptions Options() => new()
    {
        ServerInfo = new Implementation { Name = Config.Name, Version = Config.Version },
        ToolCollection = [McpServerTool.Create(GetOrderStatus), McpServerTool.Create(SearchFaq)],
    };
}

public static class SupportServer
{
    /// <summary>Runs the server over stdio. Logs go to stderr: stdout carries the protocol.</summary>
    public static async Task RunStdioAsync(string[] args)
    {
        var builder = Host.CreateApplicationBuilder(args);
        builder.Logging.AddConsole(o => o.LogToStandardErrorThreshold = LogLevel.Trace);
        var options = SupportTools.Options();
        builder.Services
            .AddMcpServer(o => o.ServerInfo = options.ServerInfo)
            .WithStdioServerTransport()
            .WithTools(options.ToolCollection!);
        await builder.Build().RunAsync();
    }

    /// <summary>An in-process server connected to a client through pipes, for tests and the default agent setup.</summary>
    public static async Task<(McpClient Client, IAsyncDisposable Server)> ConnectInProcessAsync(CancellationToken ct = default)
    {
        var clientToServer = new Pipe();
        var serverToClient = new Pipe();
        var server = McpServer.Create(
            new StreamServerTransport(clientToServer.Reader.AsStream(), serverToClient.Writer.AsStream()), SupportTools.Options());
        _ = server.RunAsync(ct);
        var client = await McpClient.CreateAsync(
            new StreamClientTransport(clientToServer.Writer.AsStream(), serverToClient.Reader.AsStream()), cancellationToken: ct);
        return (client, server);
    }
}
