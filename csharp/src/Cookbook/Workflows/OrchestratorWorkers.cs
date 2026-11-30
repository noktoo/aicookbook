// 04 · Orchestrator-workers: plan at runtime, write sections, review. Spec: recipes/workflows/04-orchestrator-workers
namespace Cookbook.Workflows;

public static class OrchestratorWorkers
{
    private static readonly Recipe Recipe = new("workflows/04-orchestrator-workers");

    private static string FormatSections(IEnumerable<WrittenSection> sections) =>
        string.Join("\n\n", sections.Select(s => $"=== {s.SectionType} ===\n{s.Content.Content}"));

    public static async Task<OrchestratorResult> RunAsync(ILlmClient llm, OrchestratorInput input, CancellationToken ct = default)
    {
        var config = Recipe.Config<OrchestratorConfig>();
        var system = Recipe.Prompt("system");

        // Orchestrator: decide which subtasks exist
        var plan = await llm.AskAsync<OrchestratorPlan>(Recipe, system, Recipe.Prompt("orchestrator.user", new Dictionary<string, object>
        {
            ["topic"] = input.Topic,
            ["target_length"] = input.TargetLength ?? config.DefaultTargetLength,
            ["style"] = input.Style ?? config.DefaultStyle,
        }), "orchestrator_plan", ct);
        Console.Error.WriteLine($"planned {plan.Sections.Count} sections");

        // Workers: one call per planned section, each sees the sections written so far
        var sections = new List<WrittenSection>();
        foreach (var task in plan.Sections)
        {
            Console.Error.WriteLine($"writing section: {task.SectionType}");
            var previous = FormatSections(sections);
            var content = await llm.AskAsync<SectionContent>(Recipe, system, Recipe.Prompt("worker.user", new Dictionary<string, object>
            {
                ["topic"] = input.Topic,
                ["section_type"] = task.SectionType,
                ["description"] = task.Description,
                ["style_guide"] = task.StyleGuide,
                ["target_length"] = task.TargetLength,
                ["previous_sections"] = previous.Length > 0 ? previous : "This is the first section.",
            }), "section_content", ct);
            sections.Add(new WrittenSection(task.SectionType, content));
        }

        // Reviewer: synthesise and polish
        var review = await llm.AskAsync<ReviewFeedback>(Recipe, system, Recipe.Prompt("reviewer.user", new Dictionary<string, object>
        {
            ["topic"] = input.Topic,
            ["audience"] = plan.TargetAudience,
            ["sections"] = FormatSections(sections),
        }), "review_feedback", ct);

        return new OrchestratorResult(plan, sections, review);
    }
}
