package cookbook.blocks;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Building block 08 · Streaming: the answer as text deltas. Spec:
 * recipes/building-blocks/08-streaming
 */
public final class Streaming {
    private static final Recipe RECIPE = new Recipe("building-blocks/08-streaming");

    private Streaming() {}

    public record Input(String prompt) {}

    public record Result(String answer, int chunks) {}

    /** The deltas, for callers that forward them (SSE, a terminal). */
    public static void stream(LlmClient llm, Input input, Consumer<String> onDelta) {
        llm.streamText(
                RECIPE.prompt("system"), List.of(Chat.Message.user(input.prompt())), onDelta);
    }

    public static Result run(LlmClient llm, Input input) {
        return run(llm, input, delta -> {});
    }

    public static Result run(LlmClient llm, Input input, Consumer<String> onDelta) {
        List<String> parts = new ArrayList<>();
        stream(
                llm,
                input,
                delta -> {
                    parts.add(delta);
                    onDelta.accept(delta);
                });
        return new Result(String.join("", parts), parts.size());
    }
}
