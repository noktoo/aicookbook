package cookbook.blocks;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Building block 07 · Feedback: human approval, asynchronous. Spec:
 * recipes/building-blocks/07-feedback
 */
public final class Feedback {
    private static final Recipe RECIPE = new Recipe("building-blocks/07-feedback");

    private Feedback() {}

    public record Decision(boolean approved, String comment) {}

    public record Input(String request, List<Decision> decisions) {}

    public record Review(boolean approved, String comment) {}

    public record Result(String status, String draft, int revisions, List<Review> reviews) {}

    record Config(int maxRevisions) {}

    public static Result run(LlmClient llm, Input input) {
        String system = RECIPE.prompt("system");
        List<Decision> decisions = input.decisions() == null ? List.of() : input.decisions();
        int maxRevisions = RECIPE.config(Config.class).maxRevisions();
        String draft = llm.chat(system, List.of(Chat.Message.user(input.request()))).text();
        int revisions = 0;
        List<Review> reviews = new ArrayList<>();

        while (true) {
            // No decision yet: hand back and resume later, never block waiting for a human
            if (reviews.size() == decisions.size())
                return new Result("pending_approval", draft, revisions, List.copyOf(reviews));
            Decision decision = decisions.get(reviews.size());
            String comment = decision.comment() == null ? "" : decision.comment();
            reviews.add(new Review(decision.approved(), comment));
            if (decision.approved())
                return new Result("approved", draft, revisions, List.copyOf(reviews));
            if (revisions == maxRevisions)
                return new Result("rejected", draft, revisions, List.copyOf(reviews));

            draft =
                    llm.chat(
                                    system,
                                    List.of(
                                            Chat.Message.user(input.request()),
                                            Chat.Message.assistant(draft),
                                            Chat.Message.user(
                                                    RECIPE.prompt(
                                                            "revise.user",
                                                            Map.of("comment", comment)))))
                            .text();
            revisions++;
        }
    }
}
