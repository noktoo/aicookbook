package cookbook.workflows;

import static cookbook.workflows.Types.*;

import com.fasterxml.jackson.databind.JsonNode;
import cookbook.LlmClient;
import cookbook.Recipe;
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

    static {
        Map<String, Workflow> workflows = new LinkedHashMap<>();
        workflows.put("01-prompt-chaining", wrap(PromptChainingInput.class, PromptChaining::run));
        workflows.put("02-routing", wrap(RoutingInput.class, Routing::run));
        workflows.put("03-parallelization", wrap(ParallelizationInput.class, Parallelization::run));
        workflows.put("04-orchestrator-workers", wrap(OrchestratorInput.class, OrchestratorWorkers::run));
        WORKFLOWS = Map.copyOf(workflows);
    }
}
