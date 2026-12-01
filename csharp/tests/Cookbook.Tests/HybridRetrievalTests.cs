// Chunking, fusion, text helpers and metrics against the shared fixtures and hand-computed values.
using System.Net;
using System.Text;
using System.Text.Json.Nodes;
using Cookbook;
using Cookbook.Evals;
using Cookbook.Knowledge;
using Xunit;

public class HybridRetrievalTests
{
    [Fact]
    public void ProducesTheSharedChunkIdsAndTitles()
    {
        var expected = new Recipe("knowledge/hybrid-retrieval").ReadAsset<List<JsonObject>>("fixtures/chunks.json")
            .Select(c => ((string)c["id"]!, (string)c["title"]!)).ToList();
        Assert.Equal(expected, HybridRetrieval.LoadChunks().Select(c => (c.Id, c.Title)).ToList());
    }

    [Fact]
    public void SkipsCodeFencesAndNumbersDuplicateSlugs()
    {
        var chunks = HybridRetrieval.ChunkMarkdown("f.md", "# T\nintro\n```\n# not a heading\n```\n## A\none\n## A\ntwo\n### Empty\n");
        Assert.Equal(new[] { ("f.md#t", "T"), ("f.md#a", "T > A"), ("f.md#a-2", "T > A") }, chunks.Select(c => (c.Id, c.Title)).ToList());
    }

    [Fact]
    public void SharesTheTextHelpers()
    {
        Assert.Equal(new[] { "hello", "world", "v2", "0", "rger" }, TextTools.Tokenize("Hello, World! v2.0 — ÄRGER"));
        Assert.Equal(0x5CD3477Eu, TextTools.Fnv1a32("deploy"));
        Assert.Equal(0x811C9DC5u, TextTools.Fnv1a32(""));
        Assert.Equal(0.1235, TextTools.Round4(0.12345));
        Assert.Equal(0.6667, TextTools.Round4(2.0 / 3));
    }

    [Fact]
    public void HashEmbedderIsNormalisedAndDeterministic()
    {
        var vectors = new HashEmbedder().Embed(["nightly deploy", "nightly deploy", "!!!"]);
        Assert.Equal(vectors[0], vectors[1]);
        Assert.Equal(256, vectors[0].Length);
        Assert.Equal(1.0, vectors[0].Sum(x => x * x), 12);
        Assert.All(vectors[2], x => Assert.Equal(0, x));
    }

    [Fact]
    public void FusesRanksNotScores() =>
        Assert.Equal(new[] { "a", "c", "b" }, HybridRetrieval.Rrf([new List<string> { "a", "b", "c" }, new List<string> { "c", "a" }], 60));

    [Fact]
    public void ComputesTheMetrics()
    {
        Assert.Equal(0.5, RetrievalQuality.Recall(["x", "a", "y"], new HashSet<string> { "a", "b" }, 10));
        Assert.Equal(0.5, RetrievalQuality.Mrr(["x", "a"], new HashSet<string> { "a" }, 10));
        Assert.Equal(1 / Math.Log2(3), RetrievalQuality.Ndcg(["x", "a"], new HashSet<string> { "a" }, 10), 12);
    }

    private sealed class FakeOllama(string body) : HttpMessageHandler
    {
        public List<(string Path, JsonNode Body)> Seen { get; } = [];

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Seen.Add((request.RequestUri!.AbsolutePath, JsonNode.Parse(await request.Content!.ReadAsStringAsync(cancellationToken))!));
            return new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(body, Encoding.UTF8, "application/json") };
        }
    }

    [Fact]
    public async Task OllamaEmbeddingsUseApiEmbed()
    {
        var fake = new FakeOllama("""{"model":"embeddinggemma","embeddings":[[0.6,0.8],[1,0]]}""");
        var llm = new OllamaLlmClient("qwen3:8b", "http://ollama.test", new HttpClient(fake), "embeddinggemma");
        var vectors = await llm.EmbedAsync(["a", "b"]);
        Assert.Equal(new[] { 0.6, 0.8 }, vectors[0]);
        Assert.Equal(new[] { 1.0, 0.0 }, vectors[1]);
        Assert.Equal("/api/embed", fake.Seen[0].Path);
        Assert.True(JsonNode.DeepEquals(JsonNode.Parse("""{"model":"embeddinggemma","input":["a","b"]}"""), fake.Seen[0].Body));
    }
}
