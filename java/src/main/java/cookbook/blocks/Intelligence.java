package cookbook.blocks;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.List;

/**
 * Building block 01 · Intelligence: one plain LLM call. Spec:
 * recipes/building-blocks/01-intelligence
 */
public final class Intelligence {
    private static final Recipe RECIPE = new Recipe("building-blocks/01-intelligence");

    private Intelligence() {}

    public record Input(String prompt) {}

    public record Result(String answer) {}

    public static Result run(LlmClient llm, Input input) {
        return new Result(
                llm.chat(RECIPE.prompt("system"), List.of(Chat.Message.user(input.prompt())))
                        .text());
    }
}
