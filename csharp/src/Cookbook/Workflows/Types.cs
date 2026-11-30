// Step and result types. Serialized with snake_case naming (see Json.Options) to match the shared schemas.
namespace Cookbook.Workflows;

public sealed record EventExtraction(string Description, bool IsCalendarEvent, double ConfidenceScore);
public sealed record EventDetails(string Name, string Date, int DurationMinutes, IReadOnlyList<string> Participants);
public sealed record EventConfirmation(string ConfirmationMessage, string? CalendarLink);
public sealed record PromptChainingInput(string UserInput, string? Today = null);
public sealed record PromptChainingResult(string Status, EventExtraction Extraction, EventDetails? Details, EventConfirmation? Confirmation);

public sealed record CalendarRequestType(string RequestType, double ConfidenceScore, string Description);
public sealed record Change(string Field, string NewValue);
public sealed record ModifyEventDetails(string EventIdentifier, IReadOnlyList<Change> Changes,
    IReadOnlyList<string> ParticipantsToAdd, IReadOnlyList<string> ParticipantsToRemove);
public sealed record CalendarResponse(bool Success, string Message, string? CalendarLink);
public sealed record RoutingInput(string UserInput, string? Today = null);
public sealed record RoutingResult(string Status, CalendarRequestType Route, object? Details, CalendarResponse? Response);

public sealed record CalendarValidation(bool IsCalendarRequest, double ConfidenceScore);
public sealed record SecurityCheck(bool IsSafe, IReadOnlyList<string> RiskFlags);
public sealed record ParallelizationInput(string UserInput);
public sealed record ParallelizationResult(bool Valid, CalendarValidation Calendar, SecurityCheck Security);

public sealed record SubTask(string SectionType, string Description, string StyleGuide, int TargetLength);
public sealed record OrchestratorPlan(string TopicAnalysis, string TargetAudience, IReadOnlyList<SubTask> Sections);
public sealed record SectionContent(string Content, IReadOnlyList<string> KeyPoints);
public sealed record ReviewFeedback(double CohesionScore, IReadOnlyList<SectionEdit> SuggestedEdits, string FinalVersion);
public sealed record SectionEdit(string SectionName, string SuggestedEdit);
public sealed record WrittenSection(string SectionType, SectionContent Content);
public sealed record OrchestratorInput(string Topic, int? TargetLength = null, string? Style = null);
public sealed record OrchestratorResult(OrchestratorPlan Plan, IReadOnlyList<WrittenSection> Sections, ReviewFeedback Review);

internal sealed record ThresholdConfig(double ConfidenceThreshold);
internal sealed record ChainingConfig(double ConfidenceThreshold, string AssistantName);
internal sealed record OrchestratorConfig(int DefaultTargetLength, string DefaultStyle);
