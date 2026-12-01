// Usage, cost and tracing for every LLM call: OpenTelemetry GenAI spans (via System.Diagnostics.Activity) plus a
// listener hook (e.g. UsageMeter). Without a listener on the ActivitySource (an OpenTelemetry SDK with
// AddSource("polyglot-ai-cookbook")) no activity is created; with one, spans follow the GenAI semantic conventions.
using System.Runtime.CompilerServices;
using System.Diagnostics;
using System.Text.Json;

namespace Cookbook;

public sealed record LlmCall(
    string Provider, string Model, string Operation, string? SchemaName, long? InputTokens, long? OutputTokens,
    double DurationMs, string? Error);

public sealed class Usage
{
    public long? InputTokens { get; private set; }
    public long? OutputTokens { get; private set; }

    public void Set(long? input, long? output) => (InputTokens, OutputTokens) = (input, output);
}

public static class Telemetry
{
    public static readonly ActivitySource Source = new("polyglot-ai-cookbook");
    private static readonly List<Action<LlmCall>> Listeners = [];

    public static void AddListener(Action<LlmCall> listener)
    {
        lock (Listeners) Listeners.Add(listener);
    }

    public static void RemoveListener(Action<LlmCall> listener)
    {
        lock (Listeners) Listeners.Remove(listener);
    }

    /// <summary>ObserveAsync for a stream: the activity stays open until the last delta, an error or the consumer stops.</summary>
    public static async IAsyncEnumerable<string> ObserveStreamAsync(
        string provider, string model, Func<Usage, CancellationToken, IAsyncEnumerable<string>> source,
        [EnumeratorCancellation] CancellationToken cancellationToken = default)
    {
        using var activity = Source.StartActivity($"chat {model}", ActivityKind.Client);
        activity?.SetTag("gen_ai.provider.name", provider);
        activity?.SetTag("gen_ai.operation.name", "chat");
        activity?.SetTag("gen_ai.request.model", model);
        var usage = new Usage();
        var watch = Stopwatch.StartNew();
        string? error = null;
        try
        {
            await using var deltas = source(usage, cancellationToken).GetAsyncEnumerator(cancellationToken);
            while (true)
            {
                bool more;
                try
                {
                    more = await deltas.MoveNextAsync();
                }
                catch (Exception e)
                {
                    error = e is LlmException llm ? llm.Code : e.GetType().Name;
                    activity?.SetTag("error.type", error);
                    activity?.SetStatus(ActivityStatusCode.Error);
                    throw;
                }
                if (!more) break;
                yield return deltas.Current;
            }
        }
        finally
        {
            if (usage.InputTokens is { } input) activity?.SetTag("gen_ai.usage.input_tokens", input);
            if (usage.OutputTokens is { } output) activity?.SetTag("gen_ai.usage.output_tokens", output);
            var record = new LlmCall(provider, model, "chat", null, usage.InputTokens, usage.OutputTokens,
                watch.Elapsed.TotalMilliseconds, error);
            Action<LlmCall>[] snapshot;
            lock (Listeners) snapshot = [.. Listeners];
            foreach (var listener in snapshot) listener(record);
        }
    }

    /// <summary>Times the call, records the usage the callback sets, emits a span and notifies listeners (also on errors).</summary>
    public static async Task<T> ObserveAsync<T>(
        string provider, string model, string operation, string? schemaName, Func<Usage, Task<T>> call)
    {
        using var activity = Source.StartActivity($"{operation} {model}", ActivityKind.Client);
        activity?.SetTag("gen_ai.provider.name", provider);
        activity?.SetTag("gen_ai.operation.name", operation);
        activity?.SetTag("gen_ai.request.model", model);
        var usage = new Usage();
        var watch = Stopwatch.StartNew();
        string? error = null;
        try
        {
            return await call(usage);
        }
        catch (Exception e)
        {
            error = e is LlmException llm ? llm.Code : e.GetType().Name;
            activity?.SetTag("error.type", error);
            activity?.SetStatus(ActivityStatusCode.Error);
            throw;
        }
        finally
        {
            if (usage.InputTokens is { } input) activity?.SetTag("gen_ai.usage.input_tokens", input);
            if (usage.OutputTokens is { } output) activity?.SetTag("gen_ai.usage.output_tokens", output);
            var record = new LlmCall(provider, model, operation, schemaName, usage.InputTokens, usage.OutputTokens,
                watch.Elapsed.TotalMilliseconds, error);
            Action<LlmCall>[] snapshot;
            lock (Listeners) snapshot = [.. Listeners];
            foreach (var listener in snapshot) listener(record);
        }
    }
}

public sealed record ModelPrice(double InputPerMtok, double OutputPerMtok);
public sealed record Pricing(string AsOf, Dictionary<string, ModelPrice> Models);
public sealed record UsageRow(int Calls, int Errors, long InputTokens, long OutputTokens, double? CostUsd);
public sealed record UsageSummary(Dictionary<string, UsageRow> ByModel, int Calls, double? CostUsd, string PricesAsOf);

/// <summary>Collects calls while registered; Summary() totals them per provider/model with an estimated cost.</summary>
public sealed class UsageMeter
{
    private readonly List<LlmCall> _calls = [];

    public IReadOnlyList<LlmCall> Calls
    {
        get { lock (_calls) return [.. _calls]; }
    }

    public void Record(LlmCall call)
    {
        lock (_calls) _calls.Add(call);
    }

    public static Pricing LoadPricing() =>
        JsonSerializer.Deserialize<Pricing>(File.ReadAllText(Path.Combine(Recipe.RecipesDir(), "pricing.json")), Json.Options)!;

    /// <summary>USD for one call from the list prices; null if the model is not in the table or tokens are unknown.</summary>
    public static double? CostUsd(LlmCall call, Pricing pricing)
    {
        if (!pricing.Models.TryGetValue($"{call.Provider}/{call.Model}", out var price)
            && !pricing.Models.TryGetValue($"{call.Provider}/*", out price)) return null;
        if (call.InputTokens is not { } input) return null;
        return (input * price.InputPerMtok + (call.OutputTokens ?? 0) * price.OutputPerMtok) / 1_000_000;
    }

    public UsageSummary Summary(Pricing? pricing = null)
    {
        pricing ??= LoadPricing();
        var rows = new Dictionary<string, UsageRow>();
        foreach (var call in Calls)
        {
            var key = $"{call.Provider}/{call.Model}";
            var row = rows.GetValueOrDefault(key) ?? new UsageRow(0, 0, 0, 0, 0);
            var cost = CostUsd(call, pricing);
            rows[key] = new UsageRow(row.Calls + 1, row.Errors + (call.Error is null ? 0 : 1),
                row.InputTokens + (call.InputTokens ?? 0), row.OutputTokens + (call.OutputTokens ?? 0),
                cost is null || row.CostUsd is null ? null : row.CostUsd + cost);
        }
        double? total = rows.Values.Any(r => r.CostUsd is null) ? null : rows.Values.Sum(r => r.CostUsd!.Value);
        return new UsageSummary(rows, Calls.Count, total, pricing.AsOf);
    }
}
