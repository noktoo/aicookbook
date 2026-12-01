package cookbook.workflows;

import com.fasterxml.jackson.annotation.JsonProperty;

import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 05 · Evaluator-optimizer: generate, check, give feedback, repeat. Spec:
 * recipes/workflows/05-evaluator-optimizer
 */
public final class EvaluatorOptimizer {
    private static final Logger LOG = Logger.getLogger(EvaluatorOptimizer.class.getName());
    private static final Recipe RECIPE = new Recipe("workflows/05-evaluator-optimizer");

    private EvaluatorOptimizer() {}

    public record Input(String task, List<String> criteria, Integer maxWords) {}

    public record Draft(String content, String notes) {}

    public record Evaluation(String status, String feedback, List<String> issues) {}

    public record Attempt(Draft draft, String evaluatedBy, Evaluation evaluation) {}

    /** {@code final} is a Java keyword, so the component is renamed and mapped back for JSON. */
    public record Result(
            String status,
            int iterations,
            @JsonProperty("final") String finalText,
            List<Attempt> history) {}

    record IterationConfig(int maxIterations) {}

    /** Deterministic checks in code. Returns an evaluation if a rule fails, otherwise null. */
    private static Evaluation ruleCheck(String content, Integer maxWords) {
        String trimmed = content.strip();
        int words = trimmed.isEmpty() ? 0 : trimmed.split("\\s+").length;
        if (maxWords != null && words > maxWords) {
            return new Evaluation(
                    "NEEDS_IMPROVEMENT",
                    "The text has %d words; the limit is %d. Shorten it."
                            .formatted(words, maxWords),
                    List.of("At most %d words".formatted(maxWords)));
        }
        return null;
    }

    private static String formatAttempts(List<Attempt> history) {
        if (history.isEmpty()) return "None yet.";
        return IntStream.range(0, history.size())
                .mapToObj(
                        i ->
                                "Attempt "
                                        + (i + 1)
                                        + ":\n"
                                        + history.get(i).draft().content()
                                        + "\nFeedback: "
                                        + history.get(i).evaluation().feedback())
                .collect(Collectors.joining("\n\n"));
    }

    public static Result run(LlmClient llm, Input input) {
        String criteria =
                input.criteria().stream().map(c -> "- " + c).collect(Collectors.joining("\n"));
        List<Attempt> history = new ArrayList<>();
        int maxIterations = RECIPE.config(IterationConfig.class).maxIterations();

        for (int iteration = 1; iteration <= maxIterations; iteration++) {
            // Generate, with all earlier attempts and their feedback
            Draft draft =
                    llm.ask(
                            RECIPE,
                            RECIPE.prompt("generator.system"),
                            RECIPE.prompt(
                                    "generator.user",
                                    Map.of(
                                            "task",
                                            input.task(),
                                            "criteria",
                                            criteria,
                                            "previous_attempts",
                                            formatAttempts(history))),
                            "draft",
                            Draft.class);

            // Cheap rule checks first; the LLM evaluator only judges what code cannot
            Evaluation evaluation = ruleCheck(draft.content(), input.maxWords());
            String evaluatedBy = "rule";
            if (evaluation == null) {
                evaluation =
                        llm.ask(
                                RECIPE,
                                RECIPE.prompt("evaluator.system"),
                                RECIPE.prompt(
                                        "evaluator.user",
                                        Map.of(
                                                "task",
                                                input.task(),
                                                "criteria",
                                                criteria,
                                                "draft",
                                                draft.content())),
                                "evaluation",
                                Evaluation.class);
                evaluatedBy = "llm";
            }

            history.add(new Attempt(draft, evaluatedBy, evaluation));
            int current = iteration;
            String status = evaluation.status(), by = evaluatedBy;
            LOG.info(() -> "iteration " + current + ": " + status + " (" + by + ")");
            if ("PASS".equals(evaluation.status())) {
                return new Result("accepted", iteration, draft.content(), List.copyOf(history));
            }
        }

        LOG.warning("max iterations reached without PASS");
        return new Result(
                "max_iterations_reached",
                history.size(),
                history.getLast().draft().content(),
                List.copyOf(history));
    }
}
