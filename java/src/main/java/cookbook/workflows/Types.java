package cookbook.workflows;

import java.util.List;

/**
 * Step and result types. Serialized with snake_case naming (see Recipe.JSON) to match the shared
 * schemas.
 */
public final class Types {
    private Types() {}

    public record EventExtraction(
            String description, boolean isCalendarEvent, double confidenceScore) {}

    public record EventDetails(
            String name, String date, int durationMinutes, List<String> participants) {}

    public record EventConfirmation(String confirmationMessage, String calendarLink) {}

    public record PromptChainingInput(String userInput, String today) {}

    public record PromptChainingResult(
            String status,
            EventExtraction extraction,
            EventDetails details,
            EventConfirmation confirmation) {}

    public record CalendarRequestType(
            String requestType, double confidenceScore, String description) {}

    public record Change(String field, String newValue) {}

    public record ModifyEventDetails(
            String eventIdentifier,
            List<Change> changes,
            List<String> participantsToAdd,
            List<String> participantsToRemove) {}

    public record CalendarResponse(boolean success, String message, String calendarLink) {}

    public record RoutingInput(String userInput, String today) {}

    public record RoutingResult(
            String status, CalendarRequestType route, Object details, CalendarResponse response) {}

    public record CalendarValidation(boolean isCalendarRequest, double confidenceScore) {}

    public record SecurityCheck(boolean isSafe, List<String> riskFlags) {}

    public record ParallelizationInput(String userInput) {}

    public record ParallelizationResult(
            boolean valid, CalendarValidation calendar, SecurityCheck security) {}

    public record SubTask(
            String sectionType, String description, String styleGuide, int targetLength) {}

    public record OrchestratorPlan(
            String topicAnalysis, String targetAudience, List<SubTask> sections) {}

    public record SectionContent(String content, List<String> keyPoints) {}

    public record SectionEdit(String sectionName, String suggestedEdit) {}

    public record ReviewFeedback(
            double cohesionScore, List<SectionEdit> suggestedEdits, String finalVersion) {}

    public record WrittenSection(String sectionType, SectionContent content) {}

    public record OrchestratorInput(String topic, Integer targetLength, String style) {}

    public record OrchestratorResult(
            OrchestratorPlan plan, List<WrittenSection> sections, ReviewFeedback review) {}

    record ThresholdConfig(double confidenceThreshold) {}

    record ChainingConfig(double confidenceThreshold, String assistantName) {}

    record OrchestratorConfig(int defaultTargetLength, String defaultStyle) {}
}
