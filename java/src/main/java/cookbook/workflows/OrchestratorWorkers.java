package cookbook.workflows;

import static cookbook.workflows.Types.*;

import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * 04 · Orchestrator-workers: plan at runtime, write sections, review. Spec:
 * recipes/workflows/04-orchestrator-workers
 */
public final class OrchestratorWorkers {
    private static final Logger LOG = Logger.getLogger(OrchestratorWorkers.class.getName());
    private static final Recipe RECIPE = new Recipe("workflows/04-orchestrator-workers");

    private OrchestratorWorkers() {}

    public static OrchestratorResult run(LlmClient llm, OrchestratorInput input) {
        OrchestratorConfig config = RECIPE.config(OrchestratorConfig.class);
        String system = RECIPE.prompt("system");

        // Orchestrator: decide which subtasks exist
        OrchestratorPlan plan =
                llm.ask(
                        RECIPE,
                        system,
                        RECIPE.prompt(
                                "orchestrator.user",
                                Map.of(
                                        "topic", input.topic(),
                                        "target_length",
                                                input.targetLength() != null
                                                        ? input.targetLength()
                                                        : config.defaultTargetLength(),
                                        "style",
                                                input.style() != null
                                                        ? input.style()
                                                        : config.defaultStyle())),
                        "orchestrator_plan",
                        OrchestratorPlan.class);
        LOG.info(() -> "planned " + plan.sections().size() + " sections");

        // Workers: one call per planned section, each sees the sections written so far
        List<WrittenSection> sections = new ArrayList<>();
        for (SubTask task : plan.sections()) {
            LOG.info(() -> "writing section: " + task.sectionType());
            String previous = format(sections);
            SectionContent content =
                    llm.ask(
                            RECIPE,
                            system,
                            RECIPE.prompt(
                                    "worker.user",
                                    Map.of(
                                            "topic", input.topic(),
                                            "section_type", task.sectionType(),
                                            "description", task.description(),
                                            "style_guide", task.styleGuide(),
                                            "target_length", task.targetLength(),
                                            "previous_sections",
                                                    previous.isEmpty()
                                                            ? "This is the first section."
                                                            : previous)),
                            "section_content",
                            SectionContent.class);
            sections.add(new WrittenSection(task.sectionType(), content));
        }

        // Reviewer: synthesise and polish
        ReviewFeedback review =
                llm.ask(
                        RECIPE,
                        system,
                        RECIPE.prompt(
                                "reviewer.user",
                                Map.of(
                                        "topic", input.topic(),
                                        "audience", plan.targetAudience(),
                                        "sections", format(sections))),
                        "review_feedback",
                        ReviewFeedback.class);

        return new OrchestratorResult(plan, List.copyOf(sections), review);
    }

    private static String format(List<WrittenSection> sections) {
        return sections.stream()
                .map(s -> "=== " + s.sectionType() + " ===\n" + s.content().content())
                .collect(Collectors.joining("\n\n"));
    }
}
