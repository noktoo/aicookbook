package cookbook.blocks;

import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Building block 04 · Validation: structured output plus semantic checks in code. Spec:
 * recipes/building-blocks/04-validation
 */
public final class Validation {
    private static final Recipe RECIPE = new Recipe("building-blocks/04-validation");

    private Validation() {}

    public record Input(String input) {}

    public record TaskResult(String task, boolean completed, int priority) {}

    public record Result(String status, int attempts, TaskResult result, List<String> errors) {}

    record Config(int maxAttempts, int minPriority, int maxPriority) {}

    /** What the schema cannot express: non-empty text and value ranges. */
    static List<String> validate(TaskResult result, Config config) {
        List<String> errors = new ArrayList<>();
        if (result.task() == null || result.task().isBlank()) errors.add("task must not be empty");
        if (result.priority() < config.minPriority() || result.priority() > config.maxPriority()) {
            errors.add(
                    "priority must be between %d and %d (got %d)"
                            .formatted(
                                    config.minPriority(), config.maxPriority(), result.priority()));
        }
        return errors;
    }

    public static Result run(LlmClient llm, Input input) {
        Config config = RECIPE.config(Config.class);
        String system = RECIPE.prompt("system");
        String user = input.input();
        TaskResult result = null;
        List<String> errors = List.of();

        for (int attempt = 1; attempt <= config.maxAttempts(); attempt++) {
            result = llm.ask(RECIPE, system, user, "task_result", TaskResult.class);
            errors = validate(result, config);
            if (errors.isEmpty()) return new Result("valid", attempt, result, List.of());
            // Repair: same input, plus what was wrong
            user =
                    RECIPE.prompt(
                            "retry.user",
                            Map.of("input", input.input(), "errors", String.join("; ", errors)));
        }
        return new Result("invalid", config.maxAttempts(), result, errors);
    }
}
