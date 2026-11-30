package cookbook.workflows;

import static cookbook.workflows.Types.*;

import com.fasterxml.jackson.databind.JsonNode;
import cookbook.LlmClient;
import cookbook.Recipe;
import cookbook.evals.RoutingAccuracy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiFunction;

/** Registry: recipe id -> run(llm, input JSON) -> result JSON. */
public final class Registry {
    private Registry() {}

    public interface Workflow {
        JsonNode run(LlmClient llm, JsonNode input);
    }

    private static <I, O> Workflow wrap(Class<I> inputType, BiFunction<LlmClient, I, O> run) {
        return (llm, input) -> Recipe.JSON.valueToTree(run.apply(llm, Recipe.JSON.convertValue(input, inputType)));
    }

    public static final Map<String, Workflow> WORKFLOWS;

    /** Maps a registry id to its asset folder: eval-* -> evals/*, everything else -> workflows/*. */
    public static String recipePath(String id) {
        return id.startsWith("eval-") ? "evals/" + id.substring("eval-".length()) : "workflows/" + id;
    }

    static {
        Map<String, Workflow> workflows = new LinkedHashMap<>();
        workflows.put("01-prompt-chaining", wrap(PromptChainingInput.class, PromptChaining::run));
        workflows.put("02-routing", wrap(RoutingInput.class, Routing::run));
        workflows.put("03-parallelization", wrap(ParallelizationInput.class, Parallelization::run));
        workflows.put("04-orchestrator-workers", wrap(OrchestratorInput.class, OrchestratorWorkers::run));
        workflows.put("05-evaluator-optimizer", wrap(EvaluatorOptimizer.Input.class, EvaluatorOptimizer::run));
        workflows.put("eval-routing-accuracy", wrap(RoutingAccuracy.EvalInput.class, RoutingAccuracy::run));
        WORKFLOWS = Map.copyOf(workflows);
    }
}
