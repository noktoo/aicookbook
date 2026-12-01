package cookbook.workflows;

import static cookbook.workflows.Types.*;

import cookbook.LlmClient;
import cookbook.Recipe;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.logging.Logger;

/**
 * 02 · Routing: classify, then hand over to a specialised handler. Spec:
 * recipes/workflows/02-routing
 */
public final class Routing {
    private static final Logger LOG = Logger.getLogger(Routing.class.getName());
    private static final Recipe RECIPE = new Recipe("workflows/02-routing");

    private Routing() {}

    public static RoutingResult run(LlmClient llm, RoutingInput input) {
        Map<String, String> today =
                Map.of("today", input.today() != null ? input.today() : Recipe.todayText());
        CalendarRequestType route =
                llm.ask(
                        RECIPE,
                        RECIPE.prompt("route.system"),
                        input.userInput(),
                        "calendar_request_type",
                        CalendarRequestType.class);

        if (route.confidenceScore() < RECIPE.config(ThresholdConfig.class).confidenceThreshold()) {
            LOG.warning(() -> "low confidence: " + route.confidenceScore());
            return new RoutingResult("low_confidence", route, null, null);
        }

        return switch (route.requestType()) {
            case "new_event" -> {
                EventDetails details =
                        llm.ask(
                                RECIPE,
                                RECIPE.prompt("new_event.system", today),
                                route.description(),
                                "new_event_details",
                                EventDetails.class);
                yield new RoutingResult(
                        "handled",
                        route,
                        details,
                        new CalendarResponse(
                                true,
                                "Created new event '%s' for %s with %s"
                                        .formatted(
                                                details.name(),
                                                details.date(),
                                                String.join(", ", details.participants())),
                                "calendar://new?event=" + encode(details.name())));
            }
            case "modify_event" -> {
                ModifyEventDetails details =
                        llm.ask(
                                RECIPE,
                                RECIPE.prompt("modify_event.system", today),
                                route.description(),
                                "modify_event_details",
                                ModifyEventDetails.class);
                yield new RoutingResult(
                        "handled",
                        route,
                        details,
                        new CalendarResponse(
                                true,
                                "Modified event '%s' with the requested changes"
                                        .formatted(details.eventIdentifier()),
                                "calendar://modify?event=" + encode(details.eventIdentifier())));
            }
            default -> {
                LOG.warning(() -> "unsupported request type: " + route.requestType());
                yield new RoutingResult("unsupported", route, null, null);
            }
        };
    }

    /**
     * RFC 3986 percent encoding: URLEncoder does form encoding, so spaces must become %20, not +.
     */
    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
