package com.validexia.assessments.application;

import com.validexia.agents.application.DefinedTool;
import com.validexia.agents.application.ToolHandler;
import com.validexia.agents.domain.RiskClass;
import com.validexia.assessments.application.AssessmentData.CitationRequest;
import com.validexia.assessments.application.AssessmentData.ClaimInput;
import com.validexia.assessments.application.AssessmentData.EvidenceRequest;
import com.validexia.assessments.application.AssessmentData.FindingInput;
import com.validexia.assessments.application.AssessmentData.FindingType;
import com.validexia.assessments.application.AssessmentData.ProposedCitation;
import com.validexia.assessments.application.AssessmentData.ProposedFinding;
import com.validexia.platform.tenancy.TenantContext;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The assessment tools registered on the AgentEngine's tool registry, under the same risk classes
 * and gating as every other tool. They are thin adapters over {@link AssessmentService}: the
 * service owns the workflow, the deterministic citation verification and the approval boundary; the
 * tools exist so a registered agent can drive that workflow through a run.
 *
 * <p><b>Tenant context.</b> A tool invocation runs on a pooled thread, so the tenant is not a
 * parameter — it is the run's tenant, published onto the tool thread by {@code ToolRun}. A tool
 * that finds no tenant context fails rather than guessing one.
 *
 * <p><b>Risk classes — proposal/apply split.</b> {@code extract_claims} and {@code compare_claims}
 * are {@link RiskClass#READ} because they are proposals: they read tenant data and call a model,
 * but persist nothing — no claims, no findings, no evidence records, no audit events; the run's
 * task output is the proposal. Persisting a proposal is a separate tool — {@code apply_extraction}
 * and {@code apply_comparison}, both {@link RiskClass#SENSITIVE_WRITE} — so ModeGate parks the
 * write for a human decision in every mode, and the apply step re-verifies every citation against
 * stored text before recording it. {@code create_finding} is {@link RiskClass#SENSITIVE_WRITE}: it
 * creates a consequential record, so ModeGate always requires a human decision before it runs. The
 * created finding is {@code Pending Approval} — the tool cannot approve anything.
 *
 * <p><b>Evidence provenance.</b> The tool input carries document references only. An agent cannot
 * supply page text, a hash or an evidence record id; the service resolves the stored text and
 * verifies every quotation in code before anything is stored.
 *
 * <p><b>Prompt injection (D8).</b> Questionnaire answers and document text are supplied to the
 * model as DATA. Nothing here interprets document content as an instruction, and the service
 * verifies every citation in code before it is stored.
 */
@Configuration
public class AssessmentTools {

  private final AssessmentService assessments;
  private final ObjectMapper json;

  public AssessmentTools(AssessmentService assessments, ObjectMapper json) {
    this.assessments = assessments;
    this.json = json;
  }

  /**
   * Proposes discrete, checkable claims from questionnaire answers. READ: a proposal — nothing is
   * persisted. The output is exactly the input {@code assessment.apply_extraction} accepts.
   */
  @Bean
  ToolHandler assessmentExtractClaims() {
    return new DefinedTool(
        "assessment.extract_claims",
        RiskClass.READ,
        input -> {
          JsonNode root = parse(input);
          UUID assessmentId = requireId(root, "assessmentId");
          List<ClaimInput> answers = readClaims(root.get("answers"));
          var proposal =
              assessments.proposeExtractClaims(tenant(), userId(), assessmentId, answers);
          ObjectNode out = json.createObjectNode();
          out.put("assessmentId", proposal.assessmentId().toString());
          out.put("claimCount", proposal.claims().size());
          out.put("provider", proposal.provider());
          out.put("model", proposal.model());
          ArrayNode baseClaims = out.putArray("baseClaims");
          for (ClaimInput base : proposal.baseClaims()) {
            ObjectNode item = baseClaims.addObject();
            item.put("questionText", base.questionText());
            item.put("answerText", base.answerText());
          }
          ArrayNode claims = out.putArray("claims");
          for (ClaimInput claim : proposal.claims()) {
            ObjectNode item = claims.addObject();
            item.put("questionText", claim.questionText());
            item.put("answerText", claim.answerText());
          }
          return out.toString();
        });
  }

  /**
   * Persists an extraction proposal as the assessment's claim set. SENSITIVE_WRITE: ModeGate
   * requires a human decision in every autonomy mode, so a proposal never becomes the record
   * unattended.
   */
  @Bean
  ToolHandler assessmentApplyExtraction() {
    return new DefinedTool(
        "assessment.apply_extraction",
        RiskClass.SENSITIVE_WRITE,
        input -> {
          JsonNode root = parse(input);
          UUID assessmentId = requireId(root, "assessmentId");
          List<ClaimInput> claims = readClaims(root.get("claims"));
          var result =
              assessments.applyExtractedClaims(
                  tenant(),
                  userId(),
                  assessmentId,
                  claims,
                  optionalText(root, "provider"),
                  optionalText(root, "model"),
                  readClaims(root.get("baseClaims")));
          ObjectNode out = json.createObjectNode();
          out.put("assessmentId", result.assessmentId().toString());
          out.put("claimCount", result.claimCount());
          out.put("provider", result.provider());
          out.put("model", result.model());
          return out.toString();
        });
  }

  /**
   * Proposes findings by comparing the assessment's claims against the supplied document
   * references. READ: a proposal — citations are verified against stored text, but no finding or
   * evidence record is persisted. The input is a list of {@code documentId} + {@code pageNumber};
   * the stored text is resolved server-side. The output is exactly the input {@code
   * assessment.apply_comparison} accepts.
   */
  @Bean
  ToolHandler assessmentCompareClaims() {
    return new DefinedTool(
        "assessment.compare_claims",
        RiskClass.READ,
        input -> {
          JsonNode root = parse(input);
          UUID assessmentId = requireId(root, "assessmentId");
          List<EvidenceRequest> passages = readPassages(root.get("passages"));
          var proposal =
              assessments.proposeCompareClaims(tenant(), userId(), assessmentId, passages);
          ObjectNode out = json.createObjectNode();
          out.put("assessmentId", proposal.assessmentId().toString());
          out.put("proposalCount", proposal.findings().size());
          out.put("provider", proposal.provider());
          out.put("model", proposal.model());
          ArrayNode proposals = out.putArray("proposals");
          for (ProposedFinding finding : proposal.findings()) {
            ObjectNode item = proposals.addObject();
            item.put("claimId", finding.claimId().toString());
            item.put("findingType", finding.findingType().text());
            item.put("title", finding.title());
            item.put("explanation", finding.explanation());
            if (finding.citation() == null) {
              item.putNull("citation");
            } else {
              ObjectNode citation = item.putObject("citation");
              citation.put("documentId", finding.citation().documentId().toString());
              citation.put("pageNumber", finding.citation().pageNumber());
              citation.put("quote", finding.citation().quote());
              citation.put("quoteSha256", finding.citation().quoteSha256());
            }
          }
          return out.toString();
        });
  }

  /**
   * Persists a comparison proposal as findings. SENSITIVE_WRITE: ModeGate requires a human decision
   * in every autonomy mode. Every citation is re-verified against the stored text at apply time
   * before any evidence is recorded.
   */
  @Bean
  ToolHandler assessmentApplyComparison() {
    return new DefinedTool(
        "assessment.apply_comparison",
        RiskClass.SENSITIVE_WRITE,
        input -> {
          JsonNode root = parse(input);
          UUID assessmentId = requireId(root, "assessmentId");
          List<ProposedFinding> proposals = readProposals(root.get("proposals"));
          var result =
              assessments.applyComparison(
                  tenant(),
                  userId(),
                  assessmentId,
                  proposals,
                  optionalText(root, "provider"),
                  optionalText(root, "model"));
          ObjectNode out = json.createObjectNode();
          out.put("assessmentId", result.assessmentId().toString());
          out.put("findingCount", result.findingCount());
          out.put("provider", result.provider());
          out.put("model", result.model());
          ArrayNode findings = out.putArray("findings");
          for (var finding : result.findings()) {
            findings.add(finding.id().toString());
          }
          return out.toString();
        });
  }

  /**
   * Creates a finding as {@code Pending Approval}. SENSITIVE_WRITE: ModeGate requires a human
   * decision in every autonomy mode, so this tool never executes unattended. The evidence is a
   * document reference plus a proposed quotation; it is verified against stored text before it is
   * stored.
   */
  @Bean
  ToolHandler assessmentCreateFinding() {
    return new DefinedTool(
        "assessment.create_finding",
        RiskClass.SENSITIVE_WRITE,
        input -> {
          JsonNode root = parse(input);
          UUID assessmentId = requireId(root, "assessmentId");
          FindingType type = readFindingType(root.get("findingType"));
          String title = requireText(root, "title");
          String explanation = requireText(root, "explanation");
          UUID claimId = optionalId(root, "claimId");
          CitationRequest evidence = readEvidence(root.get("evidence"));
          var findingInput =
              new FindingInput(assessmentId, claimId, type, title, explanation, evidence);
          var result = assessments.createFinding(tenant(), userId(), findingInput);
          ObjectNode out = json.createObjectNode();
          out.put("findingId", result.findingId().toString());
          out.put("status", result.status().text());
          out.put("findingType", result.findingType().text());
          out.put("severity", result.severity().text());
          return out.toString();
        });
  }

  // -- input reading ---------------------------------------------------------------

  private UUID tenant() {
    TenantContext.Values values =
        TenantContext.current()
            .orElseThrow(
                () ->
                    new IllegalStateException("assessment tool invoked without a tenant context"));
    if (values.tenantId() == null) {
      throw new IllegalStateException("assessment tool invoked without a tenant context");
    }
    return UUID.fromString(values.tenantId());
  }

  private UUID userId() {
    TenantContext.Values values =
        TenantContext.current()
            .orElseThrow(
                () -> new IllegalStateException("assessment tool invoked without a user context"));
    if (values.userId() == null) {
      throw new IllegalStateException("assessment tool invoked without a user context");
    }
    return UUID.fromString(values.userId());
  }

  private JsonNode parse(String input) {
    try {
      JsonNode root = json.readTree(input);
      if (root == null || !root.isObject()) {
        throw new IllegalArgumentException("tool input must be a JSON object");
      }
      return root;
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalArgumentException("tool input is not valid JSON", e);
    }
  }

  private List<ClaimInput> readClaims(@Nullable JsonNode node) {
    if (node == null || !node.isArray()) {
      throw new IllegalArgumentException("answers must be an array");
    }
    List<ClaimInput> claims = new ArrayList<>();
    for (JsonNode item : node) {
      claims.add(
          new ClaimInput(requireField(item, "questionText"), requireField(item, "answerText")));
    }
    return claims;
  }

  /** Reads document references. No text and no hash are accepted from an agent. */
  private List<EvidenceRequest> readPassages(@Nullable JsonNode node) {
    if (node == null || !node.isArray()) {
      throw new IllegalArgumentException("passages must be an array");
    }
    List<EvidenceRequest> passages = new ArrayList<>();
    for (JsonNode item : node) {
      passages.add(
          new EvidenceRequest(requireId(item, "documentId"), requireInt(item, "pageNumber")));
    }
    return passages;
  }

  /** Reads a comparison proposal payload (the shape {@code compare_claims} proposes). */
  private List<ProposedFinding> readProposals(@Nullable JsonNode node) {
    if (node == null || !node.isArray()) {
      throw new IllegalArgumentException("proposals must be an array");
    }
    List<ProposedFinding> proposals = new ArrayList<>();
    for (JsonNode item : node) {
      ProposedCitation citation = null;
      JsonNode citationNode = item.get("citation");
      if (citationNode != null && !citationNode.isNull()) {
        citation =
            new ProposedCitation(
                requireId(citationNode, "documentId"),
                requireInt(citationNode, "pageNumber"),
                requireField(citationNode, "quote"),
                requireField(citationNode, "quoteSha256"));
      }
      proposals.add(
          new ProposedFinding(
              requireId(item, "claimId"),
              readFindingType(item.get("findingType")),
              requireText(item, "title"),
              requireText(item, "explanation"),
              citation));
    }
    return proposals;
  }

  /** An optional free-text field (model provenance on an apply payload); absent means "". */
  private static String optionalText(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value == null || value.isNull() ? "" : value.asText("");
  }

  private static @Nullable CitationRequest readEvidence(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    return new CitationRequest(
        requireId(node, "documentId"), requireInt(node, "pageNumber"), requireField(node, "quote"));
  }

  private static FindingType readFindingType(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      throw new IllegalArgumentException("findingType is required");
    }
    try {
      return FindingType.fromText(node.asText());
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("findingType is not a known type", e);
    }
  }

  private static UUID requireId(JsonNode node, String field) {
    return UUID.fromString(requireField(node, field));
  }

  private static @Nullable UUID optionalId(JsonNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    return UUID.fromString(value.asText());
  }

  private static String requireText(JsonNode node, String field) {
    return requireField(node, field);
  }

  private static String requireField(JsonNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || value.isNull() || value.asText().isBlank()) {
      throw new IllegalArgumentException(field + " is required");
    }
    return value.asText();
  }

  private static int requireInt(JsonNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || !value.isNumber()) {
      throw new IllegalArgumentException(field + " must be a number");
    }
    return value.asInt();
  }
}
