package cookbook.workflows;

import static cookbook.workflows.Types.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.SerializationFeature;

import cookbook.LlmClient;
import cookbook.Recipe;

import java.io.UncheckedIOException;
import java.util.Map;
import java.util.logging.Logger;

/**
 * 01 · Prompt chaining: extract -> gate -> parse -> confirm. Spec:
 * recipes/workflows/01-prompt-chaining
 */
public final class PromptChaining {
    private static final Logger LOG = Logger.getLogger(PromptChaining.class.getName());
    private static final Recipe RECIPE = new Recipe("workflows/01-prompt-chaining");

    private PromptChaining() {}

    public static PromptChainingResult run(LlmClient llm, PromptChainingInput input) {
        ChainingConfig config = RECIPE.config(ChainingConfig.class);
        String today = input.today() != null ? input.today() : Recipe.todayText();

        // Step 1: is this a calendar event at all?
        EventExtraction extraction =
                llm.ask(
                        RECIPE,
                        RECIPE.prompt("extract.system", Map.of("today", today)),
                        input.userInput(),
                        "event_extraction",
                        EventExtraction.class);

        // Gate: plain code decides whether the chain continues
        if (!extraction.isCalendarEvent()
                || extraction.confidenceScore() < config.confidenceThreshold()) {
            LOG.warning(() -> "gate failed: " + extraction);
            return new PromptChainingResult("rejected", extraction, null, null);
        }

        // Step 2: structured event details
        EventDetails details =
                llm.ask(
                        RECIPE,
                        RECIPE.prompt("parse.system", Map.of("today", today)),
                        extraction.description(),
                        "event_details",
                        EventDetails.class);

        // Step 3: user-facing confirmation, based on step 2's output
        EventConfirmation confirmation =
                llm.ask(
                        RECIPE,
                        RECIPE.prompt(
                                "confirm.system", Map.of("assistant_name", config.assistantName())),
                        toJson(details),
                        "event_confirmation",
                        EventConfirmation.class);

        return new PromptChainingResult("accepted", extraction, details, confirmation);
    }

    private static String toJson(Object value) {
        try {
            return Recipe.JSON
                    .writer()
                    .without(SerializationFeature.INDENT_OUTPUT)
                    .writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }
}
