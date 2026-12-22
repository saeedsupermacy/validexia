package com.validexia.assessments.application;

import com.validexia.agents.application.AgentPlanner;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@code assessment.review} specialist: the deterministic planner that drives the assessment
 * proposal/apply tools through an agent run. Its plan is fixed by construction, like the other
 * planners' — two steps:
 *
 * <ol>
 *   <li>A READ proposal step ({@code assessment.extract_claims} or {@code
 *       assessment.compare_claims}) that persists nothing; its task output is the proposal.
 *   <li>The matching SENSITIVE_WRITE apply step ({@code assessment.apply_extraction} / {@code
 *       assessment.apply_comparison}), bound to step 1's persisted output via {@link
 *       PlannedTask#fromTaskOutput(String, int)}. ModeGate parks it for a human decision in every
 *       autonomy mode, and the approver reviews exactly the proposal bytes step 1 produced — the
 *       engine resolves the reference verbatim, with no substitution path.
 * </ol>
 *
 * The work arrives in the run's context, never the objective (which stays a human-readable sentence
 * for the run record):
 *
 * <pre>
 * {"operation": "extract", "assessmentId": "&lt;uuid&gt;",
 *  "answers": [{"questionText": "...", "answerText": "..."}]}
 * {"operation": "compare", "assessmentId": "&lt;uuid&gt;",
 *  "passages": [{"documentId": "&lt;uuid&gt;", "pageNumber": 1}]}
 * </pre>
 *
 * The planner rebuilds the proposal input from validated fields only — unknown context members are
 * dropped, never forwarded — and a context that does not match either shape fails at plan time,
 * before anything is persisted. Evidence stays references-only: no page text, quote or hash can
 * enter through the context.
 */
@Component
public class AssessmentAgent implements AgentPlanner {

  public static final String AGENT_KEY = "assessment.review";
  public static final String EXTRACT_TOOL = "assessment.extract_claims";
  public static final String APPLY_EXTRACTION_TOOL = "assessment.apply_extraction";
  public static final String COMPARE_TOOL = "assessment.compare_claims";
  public static final String APPLY_COMPARISON_TOOL = "assessment.apply_comparison";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Override
  public String agentKey() {
    return AGENT_KEY;
  }

  @Override
  public List<PlannedTask> plan(String objective, String contextJson) {
    JsonNode context = parseContext(contextJson);
    String operation = context.path("operation").asText("");
    UUID assessmentId = requireUuid(context, "assessmentId");
    return switch (operation) {
      case "extract" ->
          List.of(
              new PlannedTask(EXTRACT_TOOL, extractInput(assessmentId, context.get("answers"))),
              PlannedTask.fromTaskOutput(APPLY_EXTRACTION_TOOL, 1));
      case "compare" ->
          List.of(
              new PlannedTask(COMPARE_TOOL, compareInput(assessmentId, context.get("passages"))),
              PlannedTask.fromTaskOutput(APPLY_COMPARISON_TOOL, 1));
      default ->
          throw new IllegalArgumentException(
              "assessment.review context operation must be \"extract\" or \"compare\", got: "
                  + operation);
    };
  }

  private String extractInput(UUID assessmentId, JsonNode answers) {
    if (answers == null || !answers.isArray() || answers.isEmpty()) {
      throw new IllegalArgumentException(
          "assessment.review extract context requires a non-empty answers array");
    }
    ObjectNode input = MAPPER.createObjectNode();
    input.put("assessmentId", assessmentId.toString());
    ArrayNode rebuilt = input.putArray("answers");
    for (JsonNode answer : answers) {
      ObjectNode item = rebuilt.addObject();
      item.put("questionText", requireText(answer, "questionText"));
      item.put("answerText", requireText(answer, "answerText"));
    }
    return input.toString();
  }

  private String compareInput(UUID assessmentId, JsonNode passages) {
    if (passages == null || !passages.isArray() || passages.isEmpty()) {
      throw new IllegalArgumentException(
          "assessment.review compare context requires a non-empty passages array");
    }
    ObjectNode input = MAPPER.createObjectNode();
    input.put("assessmentId", assessmentId.toString());
    ArrayNode rebuilt = input.putArray("passages");
    for (JsonNode passage : passages) {
      ObjectNode item = rebuilt.addObject();
      item.put("documentId", requireUuid(passage, "documentId").toString());
      JsonNode pageNumber = passage == null ? null : passage.get("pageNumber");
      if (pageNumber == null
          || !pageNumber.isIntegralNumber()
          || !pageNumber.canConvertToInt()
          || pageNumber.asInt() <= 0) {
        throw new IllegalArgumentException(
            "assessment.review passage pageNumber must be a positive integer");
      }
      item.put("pageNumber", pageNumber.asInt());
    }
    return input.toString();
  }

  private static JsonNode parseContext(String contextJson) {
    JsonNode context;
    try {
      context = MAPPER.readTree(contextJson == null ? "{}" : contextJson);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("assessment.review context must be a JSON object", e);
    }
    if (context == null || !context.isObject()) {
      throw new IllegalArgumentException("assessment.review context must be a JSON object");
    }
    return context;
  }

  private static UUID requireUuid(JsonNode node, String field) {
    String raw = node == null ? "" : node.path(field).asText("");
    try {
      return UUID.fromString(raw);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(
          "assessment.review context requires " + field + " as a uuid", e);
    }
  }

  private static String requireText(JsonNode node, String field) {
    String raw = node == null ? "" : node.path(field).asText("");
    if (raw.isBlank()) {
      throw new IllegalArgumentException("assessment.review context requires " + field);
    }
    return raw;
  }
}
