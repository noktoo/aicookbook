// Result and step types. Field names stay snake_case to match the shared schemas and the HTTP contract.

export interface EventExtraction {
  description: string;
  is_calendar_event: boolean;
  confidence_score: number;
}
export interface EventDetails {
  name: string;
  date: string;
  duration_minutes: number;
  participants: string[];
}
export interface EventConfirmation {
  confirmation_message: string;
  calendar_link: string | null;
}
export interface PromptChainingResult {
  status: "accepted" | "rejected";
  extraction: EventExtraction;
  details: EventDetails | null;
  confirmation: EventConfirmation | null;
}

export interface CalendarRequestType {
  request_type: "new_event" | "modify_event" | "other";
  confidence_score: number;
  description: string;
}
export interface ModifyEventDetails {
  event_identifier: string;
  changes: { field: string; new_value: string }[];
  participants_to_add: string[];
  participants_to_remove: string[];
}
export interface CalendarResponse {
  success: boolean;
  message: string;
  calendar_link: string | null;
}
export interface RoutingResult {
  status: "handled" | "low_confidence" | "unsupported";
  route: CalendarRequestType;
  details: EventDetails | ModifyEventDetails | null;
  response: CalendarResponse | null;
}

export interface CalendarValidation {
  is_calendar_request: boolean;
  confidence_score: number;
}
export interface SecurityCheck {
  is_safe: boolean;
  risk_flags: string[];
}
export interface ParallelizationResult {
  valid: boolean;
  calendar: CalendarValidation;
  security: SecurityCheck;
}

export interface SubTask {
  section_type: string;
  description: string;
  style_guide: string;
  target_length: number;
}
export interface OrchestratorPlan {
  topic_analysis: string;
  target_audience: string;
  sections: SubTask[];
}
export interface SectionContent {
  content: string;
  key_points: string[];
}
export interface ReviewFeedback {
  cohesion_score: number;
  suggested_edits: { section_name: string; suggested_edit: string }[];
  final_version: string;
}
export interface OrchestratorResult {
  plan: OrchestratorPlan;
  sections: { section_type: string; content: SectionContent }[];
  review: ReviewFeedback;
}
