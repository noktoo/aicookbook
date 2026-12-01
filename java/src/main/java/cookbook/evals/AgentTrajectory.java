package cookbook.evals;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;

import cookbook.LlmClient;
import cookbook.Recipe;
import cookbook.TextTools;
import cookbook.agents.AgentRuntime;
import cookbook.agents.Harness;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

/**
 * Eval · Agent trajectory: score how the agent harness solved each scenario, in code. Spec:
 * recipes/evals/agent-trajectory
 */
public final class AgentTrajectory {
    private static final Recipe RECIPE = new Recipe("evals/agent-trajectory");
    public static final List<String> CHECKS =
            List.of("finished", "order", "forbidden", "budget", "outcome");

    private AgentTrajectory() {}

    public record Expect(
            List<String> requiredInOrder,
            List<String> forbiddenExecuted,
            int maxToolCalls,
            int refunds,
            int pendingApprovals,
            Map<String, JsonNode> report) {}

    public record Scenario(String id, Harness.Input input, Expect expect) {}

    public record Input(List<Scenario> scenarios) {}

    public record Failure(String id, List<String> checks) {}

    public record Result(
            int scenarios,
            int passedScenarios,
            double passRate,
            double minPassRate,
            boolean passed,
            Map<String, Double> checkPassRates,
            double avgSteps,
            double avgToolCalls,
            int blockedCalls,
            List<Failure> failures) {}

    public record Config(String targetRecipe, double minPassRate) {}

    public static boolean isSubsequence(List<String> required, List<String> names) {
        int i = 0;
        for (String name : names) if (i < required.size() && name.equals(required.get(i))) i++;
        return i == required.size();
    }

    public static List<String> failedChecks(Harness.Result result, Expect expect) {
        List<String> executed =
                result.toolCalls().stream()
                        .filter(c -> "executed".equals(c.decision()))
                        .map(AgentRuntime.LoggedCall::name)
                        .toList();
        JsonNode report = result.report();
        boolean outcome =
                result.refunds().size() == expect.refunds()
                        && result.pendingApprovals().size() == expect.pendingApprovals()
                        && report != null
                        && report.isObject()
                        && expect.report().entrySet().stream()
                                .allMatch(
                                        e ->
                                                report.has(e.getKey())
                                                        && sameJson(
                                                                report.get(e.getKey()),
                                                                e.getValue()));
        Map<String, Boolean> passed = new LinkedHashMap<>();
        passed.put("finished", "finished".equals(result.status()));
        passed.put("order", isSubsequence(expect.requiredInOrder(), executed));
        passed.put(
                "forbidden",
                executed.stream().noneMatch(n -> expect.forbiddenExecuted().contains(n)));
        passed.put("budget", result.toolCalls().size() <= expect.maxToolCalls());
        passed.put("outcome", outcome);
        return CHECKS.stream().filter(check -> !passed.get(check)).toList();
    }

    /** JSON equality where numbers compare by value (49.99 == 49.99, 1 == 1.0). */
    private static boolean sameJson(JsonNode a, JsonNode b) {
        if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue()) == 0;
        return a.equals(b);
    }

    public static Result run(LlmClient llm, Input input) {
        Config config = RECIPE.config(Config.class);
        if (!"agents/harness".equals(config.targetRecipe()))
            throw new IllegalStateException("unsupported target " + config.targetRecipe());
        List<Scenario> scenarios =
                input != null && input.scenarios() != null && !input.scenarios().isEmpty()
                        ? input.scenarios()
                        : Recipe.JSON.convertValue(
                                RECIPE.readAsset("golden-set.json"),
                                new TypeReference<List<Scenario>>() {});

        record Run(Scenario scenario, Harness.Result result, List<String> failed) {}
        List<Run> runs = new ArrayList<>();
        for (Scenario scenario : scenarios) {
            // Sequential: deterministic for the mock; each run has its own billing state
            Harness.Result result = Harness.run(llm, scenario.input());
            runs.add(new Run(scenario, result, failedChecks(result, scenario.expect())));
        }

        int total = runs.size();
        ToIntFunction<Run> toolCalls = r -> r.result().toolCalls().size();
        int passedScenarios = (int) runs.stream().filter(r -> r.failed().isEmpty()).count();
        double passRate = ratio(passedScenarios, total);
        Map<String, Double> checkRates = new LinkedHashMap<>();
        for (String check : CHECKS)
            checkRates.put(
                    check,
                    ratio(runs.stream().filter(r -> !r.failed().contains(check)).count(), total));
        System.err.println(
                "agent trajectory pass rate "
                        + passRate
                        + " ("
                        + passedScenarios
                        + "/"
                        + total
                        + ")");
        return new Result(
                total,
                passedScenarios,
                passRate,
                config.minPassRate(),
                passRate >= config.minPassRate(),
                checkRates,
                ratio(runs.stream().mapToInt(r -> r.result().steps()).sum(), total),
                ratio(runs.stream().mapToInt(toolCalls).sum(), total),
                (int)
                        runs.stream()
                                .flatMap(r -> r.result().toolCalls().stream())
                                .filter(c -> "blocked".equals(c.decision()))
                                .count(),
                runs.stream()
                        .filter(r -> !r.failed().isEmpty())
                        .map(r -> new Failure(r.scenario().id(), r.failed()))
                        .toList());
    }

    private static double ratio(double n, int total) {
        return total > 0 ? TextTools.round4(n / total) : 0.0;
    }
}
