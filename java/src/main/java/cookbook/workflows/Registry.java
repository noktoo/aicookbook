package cookbook.workflows;

import static cookbook.workflows.Types.*;

import com.fasterxml.jackson.databind.JsonNode;

import cookbook.LlmClient;
import cookbook.Recipe;
import cookbook.blocks.Control;
import cookbook.blocks.Feedback;
import cookbook.blocks.Intelligence;
import cookbook.blocks.Memory;
import cookbook.blocks.Recovery;
import cookbook.blocks.Streaming;
import cookbook.blocks.Tools;
import cookbook.blocks.Validation;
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
        return (llm, input) ->
                Recipe.JSON.valueToTree(run.apply(llm, Recipe.JSON.convertValue(input, inputType)));
    }

    public static final Map<String, Workflow> WORKFLOWS;

    /**
     * Maps a registry id to its asset folder: eval-* -> evals/*, bb-* -> building-blocks/*, mcp-*
     * -> mcp/*, kb-* -> knowledge/*, agent-* -> agents/*, ctx-* -> context/*, else workflows/*.
     */
    public static String recipePath(String id) {
        if (id.startsWith("eval-")) return "evals/" + id.substring("eval-".length());
        if (id.startsWith("bb-")) return "building-blocks/" + id.substring("bb-".length());
        if (id.startsWith("ctx-")) return "context/" + id.substring("ctx-".length());
        if (id.startsWith("agent-")) return "agents/" + id.substring("agent-".length());
        if (id.startsWith("kb-")) return "knowledge/" + id.substring("kb-".length());
        if (id.startsWith("mcp-")) return "mcp/" + id.substring("mcp-".length());
        return "workflows/" + id;
    }

    static {
        Map<String, Workflow> workflows = new LinkedHashMap<>();
        workflows.put("01-prompt-chaining", wrap(PromptChainingInput.class, PromptChaining::run));
        workflows.put("02-routing", wrap(RoutingInput.class, Routing::run));
        workflows.put("03-parallelization", wrap(ParallelizationInput.class, Parallelization::run));
        workflows.put(
                "04-orchestrator-workers", wrap(OrchestratorInput.class, OrchestratorWorkers::run));
        workflows.put(
                "05-evaluator-optimizer",
                wrap(EvaluatorOptimizer.Input.class, EvaluatorOptimizer::run));
        workflows.put(
                "eval-routing-accuracy",
                wrap(RoutingAccuracy.EvalInput.class, RoutingAccuracy::run));
        workflows.put("bb-01-intelligence", wrap(Intelligence.Input.class, Intelligence::run));
        workflows.put("bb-02-memory", wrap(Memory.Input.class, Memory::run));
        workflows.put("bb-03-tools", wrap(Tools.Input.class, Tools::run));
        workflows.put("bb-04-validation", wrap(Validation.Input.class, Validation::run));
        workflows.put("bb-05-control", wrap(Control.Input.class, Control::run));
        workflows.put("bb-06-recovery", wrap(Recovery.Input.class, Recovery::run));
        workflows.put("bb-07-feedback", wrap(Feedback.Input.class, Feedback::run));
        workflows.put(
                "bb-08-streaming",
                wrap(Streaming.Input.class, (llm, in) -> Streaming.run(llm, in)));
        workflows.put("mcp-agent", wrap(cookbook.mcp.Agent.Input.class, cookbook.mcp.Agent::run));
        workflows.put(
                "kb-agentic-rag",
                wrap(
                        cookbook.knowledge.AgenticRag.Input.class,
                        cookbook.knowledge.AgenticRag::run));
        workflows.put(
                "kb-hybrid-retrieval",
                wrap(
                        cookbook.knowledge.HybridRetrieval.Input.class,
                        cookbook.knowledge.HybridRetrieval::run));
        workflows.put(
                "eval-retrieval-quality",
                wrap(
                        cookbook.evals.RetrievalQuality.Input.class,
                        cookbook.evals.RetrievalQuality::run));
        workflows.put(
                "eval-agent-trajectory",
                wrap(
                        cookbook.evals.AgentTrajectory.Input.class,
                        cookbook.evals.AgentTrajectory::run));
        workflows.put(
                "agent-harness",
                wrap(cookbook.agents.Harness.Input.class, cookbook.agents.Harness::run));
        workflows.put(
                "agent-multi-agent",
                wrap(cookbook.agents.Harness.Input.class, cookbook.agents.MultiAgent::run));
        workflows.put(
                "ctx-web-research",
                wrap(cookbook.context.WebResearch.Input.class, cookbook.context.WebResearch::run));
        workflows.put(
                "ctx-untrusted-content",
                wrap(
                        cookbook.context.UntrustedContent.Input.class,
                        cookbook.context.UntrustedContent::run));
        WORKFLOWS =
                java.util.Collections.unmodifiableMap(workflows); // keeps the registration order
    }
}
