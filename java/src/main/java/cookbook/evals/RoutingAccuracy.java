package cookbook.evals;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;

import cookbook.LlmClient;
import cookbook.Recipe;
import cookbook.workflows.Types.CalendarRequestType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Eval · Routing accuracy: score the 02-routing router against a golden set. Spec:
 * recipes/evals/routing-accuracy
 */
public final class RoutingAccuracy {
    private static final Logger LOG = Logger.getLogger(RoutingAccuracy.class.getName());
    private static final Recipe RECIPE = new Recipe("evals/routing-accuracy");

    private RoutingAccuracy() {}

    public record EvalCaseInput(String userInput) {}

    public record EvalCase(String id, EvalCaseInput input, String expected) {}

    public record EvalInput(List<EvalCase> cases, Boolean batch) {}

    public record LabelScore(Double precision, Double recall, int support) {}

    public record EvalFailure(String id, String expected, String predicted, double confidence) {}

    public record EvalResult(
            int total,
            int correct,
            double accuracy,
            double minAccuracy,
            boolean passed,
            Map<String, LabelScore> perLabel,
            List<EvalFailure> failures) {}

    record EvalConfig(
            String targetRecipe,
            String targetPrompt,
            String targetSchema,
            List<String> labels,
            double minAccuracy) {}

    private record Outcome(EvalCase evalCase, CalendarRequestType route) {
        boolean correct() {
            return route.requestType().equals(evalCase.expected());
        }
    }

    private static Double ratio(long numerator, long denominator) {
        return denominator == 0 ? null : (double) numerator / denominator;
    }

    public static EvalResult run(LlmClient llm, EvalInput input) {
        EvalConfig config = RECIPE.config(EvalConfig.class);
        Recipe target = new Recipe(config.targetRecipe());
        String system = target.prompt(config.targetPrompt());
        List<EvalCase> cases =
                input.cases() != null && !input.cases().isEmpty()
                        ? input.cases()
                        : Recipe.JSON.convertValue(
                                RECIPE.readAsset("golden-set.json"),
                                new TypeReference<List<EvalCase>>() {});

        // Sequential on purpose: deterministic order for the mock, gentle on rate limits
        List<Outcome> outcomes = new ArrayList<>();
        if (Boolean.TRUE.equals(input.batch())) {
            // Batch API: about half the price, results within 24 h; for large golden sets and
            // nightly runs
            JsonNode schema = target.schema(config.targetSchema());
            List<LlmClient.BatchItem> items =
                    llm.completeJsonBatch(
                            cases.stream()
                                    .map(
                                            c ->
                                                    new LlmClient.BatchRequest(
                                                            c.id(),
                                                            system,
                                                            c.input().userInput(),
                                                            config.targetSchema(),
                                                            schema))
                                    .toList());
            for (int i = 0; i < cases.size(); i++) {
                LlmClient.BatchItem item = items.get(i);
                CalendarRequestType route =
                        item.value() != null
                                ? Recipe.JSON.convertValue(item.value(), CalendarRequestType.class)
                                : new CalendarRequestType("error:" + item.error(), 0, "");
                outcomes.add(new Outcome(cases.get(i), route));
            }
        } else {
            for (EvalCase evalCase : cases) {
                CalendarRequestType route =
                        llm.ask(
                                target,
                                system,
                                evalCase.input().userInput(),
                                config.targetSchema(),
                                CalendarRequestType.class);
                outcomes.add(new Outcome(evalCase, route));
            }
        }

        long correct = outcomes.stream().filter(Outcome::correct).count();
        Map<String, LabelScore> perLabel = new LinkedHashMap<>();
        for (String label : config.labels()) {
            long tp =
                    outcomes.stream()
                            .filter(o -> o.correct() && o.evalCase().expected().equals(label))
                            .count();
            long predicted =
                    outcomes.stream().filter(o -> o.route().requestType().equals(label)).count();
            long support =
                    outcomes.stream().filter(o -> o.evalCase().expected().equals(label)).count();
            perLabel.put(
                    label, new LabelScore(ratio(tp, predicted), ratio(tp, support), (int) support));
        }

        double accuracy = outcomes.isEmpty() ? 0 : (double) correct / outcomes.size();
        LOG.info(
                () ->
                        "routing accuracy %.3f (%d/%d)"
                                .formatted(accuracy, correct, outcomes.size()));
        List<EvalFailure> failures =
                outcomes.stream()
                        .filter(o -> !o.correct())
                        .map(
                                o ->
                                        new EvalFailure(
                                                o.evalCase().id(),
                                                o.evalCase().expected(),
                                                o.route().requestType(),
                                                o.route().confidenceScore()))
                        .toList();
        return new EvalResult(
                outcomes.size(),
                (int) correct,
                accuracy,
                config.minAccuracy(),
                accuracy >= config.minAccuracy(),
                perLabel,
                failures);
    }
}
