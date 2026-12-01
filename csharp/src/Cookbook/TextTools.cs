// Small, deterministic text helpers shared by retrieval and the hash embedder (same rules in every language).
using System.Text;
using System.Text.RegularExpressions;

namespace Cookbook;

public static partial class TextTools
{
    /// <summary>Lowercase, split on anything that is not an ASCII letter or digit, drop empty pieces.</summary>
    public static List<string> Tokenize(string text) =>
        NonAlphanumeric().Split(text.ToLowerInvariant()).Where(t => t.Length > 0).ToList();

    public static uint Fnv1a32(string text)
    {
        var h = 0x811C9DC5u;
        foreach (var b in Encoding.UTF8.GetBytes(text))
        {
            h ^= b;
            h = unchecked(h * 0x01000193u);
        }
        return h;
    }

    /// <summary>Half-up rounding to 4 decimals, identical in all languages.</summary>
    public static double Round4(double value) => Math.Floor(value * 10000 + 0.5) / 10000;

    [GeneratedRegex("[^a-z0-9]+")]
    private static partial Regex NonAlphanumeric();
}
