// 04 · Orchestrator-workers: plan at runtime, write sections, review. Spec: recipes/workflows/04-orchestrator-workers
import { Recipe } from "../assets.js";
import type { LlmClient } from "../llm.js";
import { ask } from "./structured.js";
import type { OrchestratorPlan, OrchestratorResult, ReviewFeedback, SectionContent } from "./types.js";

const recipe = new Recipe("workflows/04-orchestrator-workers");

export interface OrchestratorInput {
  topic: string;
  target_length?: number;
  style?: string;
}

const formatSections = (sections: OrchestratorResult["sections"]) =>
  sections.map((s) => `=== ${s.section_type} ===\n${s.content.content}`).join("\n\n");

export async function run(llm: LlmClient, input: OrchestratorInput): Promise<OrchestratorResult> {
  const config = recipe.config<{ default_target_length: number; default_style: string }>();
  const { topic } = input;
  const system = recipe.prompt("system");

  // Orchestrator: decide which subtasks exist
  const plan = await ask<OrchestratorPlan>(
    llm,
    recipe,
    system,
    recipe.prompt("orchestrator.user", {
      topic,
      target_length: input.target_length ?? config.default_target_length,
      style: input.style ?? config.default_style,
    }),
    "orchestrator_plan",
  );
  console.info(`planned ${plan.sections.length} sections`);

  // Workers: one call per planned section, each sees the sections written so far
  const sections: OrchestratorResult["sections"] = [];
  for (const task of plan.sections) {
    console.info(`writing section: ${task.section_type}`);
    const content = await ask<SectionContent>(
      llm,
      recipe,
      system,
      recipe.prompt("worker.user", {
        topic,
        section_type: task.section_type,
        description: task.description,
        style_guide: task.style_guide,
        target_length: task.target_length,
        previous_sections: formatSections(sections) || "This is the first section.",
      }),
      "section_content",
    );
    sections.push({ section_type: task.section_type, content });
  }

  // Reviewer: synthesise and polish
  const review = await ask<ReviewFeedback>(
    llm,
    recipe,
    system,
    recipe.prompt("reviewer.user", {
      topic,
      audience: plan.target_audience,
      sections: formatSections(sections),
    }),
    "review_feedback",
  );

  return { plan, sections, review };
}
