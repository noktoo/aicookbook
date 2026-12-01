// 02 · Routing: classify, then hand over to a specialised handler. Spec: recipes/workflows/02-routing
import { Recipe, todayText } from "../assets.js";
import type { LlmClient } from "../llm.js";
import { ask } from "./structured.js";
import type { CalendarRequestType, EventDetails, ModifyEventDetails, RoutingResult } from "./types.js";

const recipe = new Recipe("workflows/02-routing");

export interface RoutingInput {
  user_input: string;
  today?: string;
}

export async function run(llm: LlmClient, input: RoutingInput): Promise<RoutingResult> {
  const today = input.today ?? todayText();
  const route = await ask<CalendarRequestType>(
    llm,
    recipe,
    recipe.prompt("route.system"),
    input.user_input,
    "calendar_request_type",
  );
  const base = { route, details: null, response: null };

  if (route.confidence_score < recipe.config<{ confidence_threshold: number }>().confidence_threshold) {
    console.warn(`low confidence: ${route.confidence_score}`);
    return { ...base, status: "low_confidence" };
  }

  switch (route.request_type) {
    case "new_event": {
      const details = await ask<EventDetails>(
        llm,
        recipe,
        recipe.prompt("new_event.system", { today }),
        route.description,
        "new_event_details",
      );
      return {
        status: "handled",
        route,
        details,
        response: {
          success: true,
          message: `Created new event '${details.name}' for ${details.date} with ${details.participants.join(", ")}`,
          calendar_link: `calendar://new?event=${encodeURIComponent(details.name)}`,
        },
      };
    }
    case "modify_event": {
      const details = await ask<ModifyEventDetails>(
        llm,
        recipe,
        recipe.prompt("modify_event.system", { today }),
        route.description,
        "modify_event_details",
      );
      return {
        status: "handled",
        route,
        details,
        response: {
          success: true,
          message: `Modified event '${details.event_identifier}' with the requested changes`,
          calendar_link: `calendar://modify?event=${encodeURIComponent(details.event_identifier)}`,
        },
      };
    }
    default:
      console.warn(`unsupported request type: ${route.request_type}`);
      return { ...base, status: "unsupported" };
  }
}
