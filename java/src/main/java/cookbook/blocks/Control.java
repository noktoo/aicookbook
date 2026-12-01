package cookbook.blocks;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.List;

/**
 * Building block 05 · Control: the LLM classifies, code decides. Spec:
 * recipes/building-blocks/05-control
 */
public final class Control {
    private static final Recipe RECIPE = new Recipe("building-blocks/05-control");

    private Control() {}

    public record Input(String input) {}

    public record IntentClassification(String intent, double confidence, String reasoning) {}

    public record Result(String intent, double confidence, String handledBy, String response) {}

    public static Result run(LlmClient llm, Input input) {
        String text = input.input();
        IntentClassification intent =
                llm.ask(
                        RECIPE,
                        RECIPE.prompt("classify.system"),
                        text,
                        "intent_classification",
                        IntentClassification.class);

        // Plain code decides what happens next; only questions need another LLM call
        return switch (intent.intent()) {
            case "question" ->
                    new Result(
                            intent.intent(),
                            intent.confidence(),
                            "llm",
                            llm.chat(
                                            RECIPE.prompt("answer.system"),
                                            List.of(Chat.Message.user(text)))
                                    .text());
            case "request" ->
                    new Result(
                            intent.intent(),
                            intent.confidence(),
                            "code",
                            "Processing your request: " + text);
            default ->
                    new Result(
                            intent.intent(),
                            intent.confidence(),
                            "code",
                            "I understand your concern about: " + text + ". Let me escalate this.");
        };
    }
}
