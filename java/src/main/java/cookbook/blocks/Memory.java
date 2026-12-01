package cookbook.blocks;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.ArrayList;
import java.util.List;

/**
 * Building block 02 · Memory: the application passes the conversation. Spec:
 * recipes/building-blocks/02-memory
 */
public final class Memory {
    private static final Recipe RECIPE = new Recipe("building-blocks/02-memory");

    private Memory() {}

    public record Input(List<Chat.Message> history, String message) {}

    public record Result(String answer, List<Chat.Message> history) {}

    public static Result run(LlmClient llm, Input input) {
        // The model is stateless: everything it should "remember" is sent again with this call
        List<Chat.Message> messages =
                new ArrayList<>(input.history() == null ? List.of() : input.history());
        messages.add(Chat.Message.user(input.message()));
        Chat.Turn turn = llm.chat(RECIPE.prompt("system"), messages);
        // Return the updated history; the caller stores it (session, database, cache)
        messages.add(Chat.Message.assistant(turn.text()));
        return new Result(turn.text(), List.copyOf(messages));
    }
}
