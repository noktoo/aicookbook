// Loads the shared, language-neutral recipe assets (prompts, schemas, config, fixtures).
using System.Globalization;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace Cookbook;

public static class Json
{
    /// <summary>snake_case on the wire, PascalCase in C#: matches the shared schemas and the HTTP contract.</summary>
    public static readonly JsonSerializerOptions Options = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.SnakeCaseLower,
        WriteIndented = true,
    };

    public static T Deserialize<T>(JsonElement element) =>
        element.Deserialize<T>(Options) ?? throw new LlmException($"Could not read {typeof(T).Name}");

    public static JsonNode? ToNode<T>(T value) => JsonSerializer.SerializeToNode(value, Options);
}

public sealed record FixtureCase(string Id, JsonObject Input, JsonObject Mock, JsonNode? Expect);

public sealed partial class Recipe
{
    public string Root { get; }

    public Recipe(string path)
    {
        Root = Path.Combine(RecipesDir(), path);
        if (!Directory.Exists(Root)) throw new DirectoryNotFoundException($"Recipe folder not found: {Root}");
    }

    public static string RecipesDir() =>
        Environment.GetEnvironmentVariable("COOKBOOK_RECIPES_DIR") ?? FindUpwards("recipes");

    public string Prompt(string name, IReadOnlyDictionary<string, object>? variables = null) =>
        Render(File.ReadAllText(Path.Combine(Root, "prompts", $"{name}.md")).Trim(), variables ?? new Dictionary<string, object>());

    public JsonElement Schema(string name) => ReadJson(Path.Combine("schemas", $"{name}.json"));

    public T Config<T>() => Json.Deserialize<T>(ReadJson("config.json"));

    public IReadOnlyList<FixtureCase> Cases() =>
        JsonSerializer.Deserialize<List<FixtureCase>>(File.ReadAllText(Path.Combine(Root, "fixtures", "cases.json")), Json.Options)!;

    /// <summary>Any other JSON asset of the recipe, e.g. an eval's golden set.</summary>
    public T ReadAsset<T>(string relative) =>
        JsonSerializer.Deserialize<T>(File.ReadAllText(Path.Combine(Root, relative)), Cookbook.Json.Options)!;

    private JsonElement ReadJson(string relative) =>
        JsonDocument.Parse(File.ReadAllText(Path.Combine(Root, relative))).RootElement.Clone();

    /// <summary>Replaces {{name}} placeholders. Unknown placeholders are an error, not silently kept.</summary>
    public static string Render(string template, IReadOnlyDictionary<string, object> variables) =>
        Placeholder().Replace(template, match =>
        {
            var key = match.Groups[1].Value;
            return variables.TryGetValue(key, out var value)
                ? Convert.ToString(value, CultureInfo.InvariantCulture) ?? ""
                : throw new KeyNotFoundException($"Missing template variable: {key}");
        });

    /// <summary>Formats a date like "Monday, November 30, 2026" regardless of the host culture.</summary>
    public static string TodayText(DateTime? date = null) =>
        (date ?? DateTime.Today).ToString("dddd, MMMM d, yyyy", CultureInfo.InvariantCulture);

    [GeneratedRegex(@"\{\{(\w+)\}\}")]
    private static partial Regex Placeholder();

    private static string FindUpwards(string folder)
    {
        for (var dir = new DirectoryInfo(AppContext.BaseDirectory); dir is not null; dir = dir.Parent)
        {
            var candidate = Path.Combine(dir.FullName, folder);
            if (Directory.Exists(candidate)) return candidate;
        }
        throw new DirectoryNotFoundException($"'{folder}' not found; set COOKBOOK_RECIPES_DIR");
    }
}
