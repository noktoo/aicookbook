// 02 · Routing: classify, then hand over to a specialised handler. Spec: recipes/workflows/02-routing
namespace Cookbook.Workflows;

public static class Routing
{
    private static readonly Recipe Recipe = new("workflows/02-routing");

    public static async Task<RoutingResult> RunAsync(ILlmClient llm, RoutingInput input, CancellationToken ct = default)
    {
        var today = new Dictionary<string, object> { ["today"] = input.Today ?? Recipe.TodayText() };
        var route = await llm.AskAsync<CalendarRequestType>(Recipe, Recipe.Prompt("route.system"),
            input.UserInput, "calendar_request_type", ct);

        if (route.ConfidenceScore < Recipe.Config<ThresholdConfig>().ConfidenceThreshold)
        {
            Console.Error.WriteLine($"low confidence: {route.ConfidenceScore}");
            return new RoutingResult("low_confidence", route, null, null);
        }

        switch (route.RequestType)
        {
            case "new_event":
                {
                    var details = await llm.AskAsync<EventDetails>(Recipe, Recipe.Prompt("new_event.system", today),
                        route.Description, "new_event_details", ct);
                    return new RoutingResult("handled", route, details, new CalendarResponse(true,
                        $"Created new event '{details.Name}' for {details.Date} with {string.Join(", ", details.Participants)}",
                        $"calendar://new?event={Uri.EscapeDataString(details.Name)}"));
                }
            case "modify_event":
                {
                    var details = await llm.AskAsync<ModifyEventDetails>(Recipe, Recipe.Prompt("modify_event.system", today),
                        route.Description, "modify_event_details", ct);
                    return new RoutingResult("handled", route, details, new CalendarResponse(true,
                        $"Modified event '{details.EventIdentifier}' with the requested changes",
                        $"calendar://modify?event={Uri.EscapeDataString(details.EventIdentifier)}"));
                }
            default:
                Console.Error.WriteLine($"unsupported request type: {route.RequestType}");
                return new RoutingResult("unsupported", route, null, null);
        }
    }
}
