package com.validexia.outcomesreview.application;

import com.validexia.documents.application.DocumentData;
import com.validexia.documents.application.DocumentService;
import com.validexia.monitoring.application.MonitoringData;
import com.validexia.monitoring.application.MonitoringService;
import com.validexia.outcomeassessment.application.OutcomeAssessmentData;
import com.validexia.outcomeassessment.application.OutcomeAssessmentService;
import com.validexia.outcomesreview.application.OutcomesReviewData.AssessmentLineage;
import com.validexia.outcomesreview.application.OutcomesReviewData.AssessmentSummary;
import com.validexia.outcomesreview.application.OutcomesReviewData.Capability;
import com.validexia.outcomesreview.application.OutcomesReviewData.ComparisonRef;
import com.validexia.outcomesreview.application.OutcomesReviewData.ComparisonScenario;
import com.validexia.outcomesreview.application.OutcomesReviewData.Coverage;
import com.validexia.outcomesreview.application.OutcomesReviewData.CoverageSection;
import com.validexia.outcomesreview.application.OutcomesReviewData.DecisionContext;
import com.validexia.outcomesreview.application.OutcomesReviewData.Effectiveness;
import com.validexia.outcomesreview.application.OutcomesReviewData.EvidenceRef;
import com.validexia.outcomesreview.application.OutcomesReviewData.ExecutionSummary;
import com.validexia.outcomesreview.application.OutcomesReviewData.HistoryPage;
import com.validexia.outcomesreview.application.OutcomesReviewData.HistoryRef;
import com.validexia.outcomesreview.application.OutcomesReviewData.InstructionPage;
import com.validexia.outcomesreview.application.OutcomesReviewData.InstructionReview;
import com.validexia.outcomesreview.application.OutcomesReviewData.MonitoringReview;
import com.validexia.outcomesreview.application.OutcomesReviewData.MonitoringReviewRef;
import com.validexia.outcomesreview.application.OutcomesReviewData.OutstandingItem;
import com.validexia.outcomesreview.application.OutcomesReviewData.Overview;
import com.validexia.outcomesreview.application.OutcomesReviewData.PackageDecisionRef;
import com.validexia.outcomesreview.application.OutcomesReviewData.PlanSummary;
import com.validexia.outcomesreview.application.OutcomesReviewData.RemediationActionRef;
import com.validexia.outcomesreview.application.OutcomesReviewData.RemediationDecisionRef;
import com.validexia.outcomesreview.application.OutcomesReviewData.RemediationReview;
import com.validexia.outcomesreview.application.OutcomesReviewData.Review;
import com.validexia.outcomesreview.application.OutcomesReviewData.RiskEventDecisionRef;
import com.validexia.outcomesreview.application.OutcomesReviewData.RiskEventReview;
import com.validexia.outcomesreview.application.OutcomesReviewData.SubmissionRef;
import com.validexia.platform.errors.ApiException;
import com.validexia.remediation.application.RemediationData;
import com.validexia.remediation.application.RemediationService;
import com.validexia.scenariodecisions.application.ScenarioDecisionData;
import com.validexia.scenariodecisions.application.ScenarioDecisionService;
import com.validexia.scenarioexecution.application.ScenarioExecutionData;
import com.validexia.scenarioexecution.application.ScenarioExecutionService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * Read-only execution outcomes and effectiveness review (M3.20). The review is a derived projection
 * composed from the existing tenant-scoped read services — scenario decision packages (M3.18),
 * decision execution (M3.19), remediation (M3.13), monitoring and risk events (M3.14), and document
 * evidence links (M3.12). It adds no tables, no functions, and no lifecycle: every read goes
 * through the owning module's SECURITY DEFINER functions under the caller's tenant context, so
 * tenant isolation and authorization are exactly the existing ones, and a review read mutates
 * nothing (no writes, no audit appends, no status changes).
 *
 * <p>Linkage is explicit only: an instruction's typed target id and recorded result id, and the
 * monitoring_id / remediation_plan_id / finding_id foreign keys on risk events. Nothing is matched
 * by title or text, and a record that cannot be linked or verified in this tenant is reported as
 * unavailable, never guessed. Execution outcome, operational outcome, effectiveness evidence, and
 * causal attribution are reported separately and never interchanged.
 */
@Service
public class OutcomesReviewService {

  static final int MAX_PLANS = 20;
  static final int MAX_INSTRUCTIONS = 1000;
  static final int MAX_DOMAIN_RECORDS = 50;
  static final int MAX_EVENTS = 100;
  static final int MAX_EVIDENCE_PER_TARGET = 50;
  static final int MAX_OUTSTANDING = 200;
  static final int HISTORY_PER_PLAN = 500;

  private static final Set<String> SAFE_PARAMETER_KEYS =
      Set.of(
          "title",
          "ownerUserId",
          "newOwnerUserId",
          "expectedCurrentOwnerUserId",
          "dueDate",
          "newCadence",
          "expectedCurrentCadence",
          "outcome");
  private static final Set<String> SAFE_RESULT_KEYS =
      Set.of(
          "findingId",
          "title",
          "ownerUserId",
          "status",
          "planId",
          "previousOwnerUserId",
          "newOwnerUserId",
          "previousStatus",
          "previousCadence",
          "newCadence",
          "nextReviewAt",
          "monitoringRecordId",
          "outcome");
  private static final Set<String> SAFE_HISTORY_KEYS =
      Set.of(
          "packageId",
          "approvedSubmissionVersion",
          "approvalDecisionId",
          "actionType",
          "targetType",
          "targetId",
          "attempt",
          "previousStatus",
          "newStatus",
          "authorizedByUserId",
          "failureCode",
          "resultType",
          "resultId",
          "cancelledInstructionCount");

  private final ScenarioDecisionService packages;
  private final ScenarioExecutionService execution;
  private final RemediationService remediation;
  private final MonitoringService monitoring;
  private final DocumentService documents;
  private final OutcomeAssessmentService outcomeAssessments;

  public OutcomesReviewService(
      ScenarioDecisionService packages,
      ScenarioExecutionService execution,
      RemediationService remediation,
      MonitoringService monitoring,
      DocumentService documents,
      OutcomeAssessmentService outcomeAssessments) {
    this.packages = packages;
    this.execution = execution;
    this.remediation = remediation;
    this.monitoring = monitoring;
    this.documents = documents;
    this.outcomeAssessments = outcomeAssessments;
  }

  /** The review Capability Matrix: what each source can establish, and what it cannot. */
  public List<Capability> capabilities() {
    return List.of(
        new Capability(
            "Decision context and exact approved version",
            "M3.18 scenario decision packages, submission versions, and decisions",
            "SUPPORTED",
            "Package status, every frozen submission version, the approval decision with actor,"
                + " time, and rationale, and the historical comparison reference. The approved"
                + " version stays identifiable even if newer versions exist.",
            "The comparison snapshot is historical preparation material, not a live measurement"
                + " and not a before/after baseline."),
        new Capability(
            "Execution reconciliation",
            "M3.19 execution plans, instructions, and append-only history",
            "SUPPORTED",
            "Per-instruction actual state mapped to SUCCEEDED / FAILED / BLOCKED / CANCELLED /"
                + " AUTHORIZED_NOT_EXECUTED / EXECUTING / UNKNOWN, with authorization and"
                + " execution actors and times kept distinct and result references verified"
                + " against the domain records.",
            "A proposed instruction is UNKNOWN (not authorized, not executed). Authorized is"
                + " never successful. Parameters are shown redacted to summary fields."),
        new Capability(
            "Remediation follow-through",
            "M3.13 remediation plans, actions, and decisions, linked by instruction target/result"
                + " ids",
            "SUPPORTED",
            "Actual plan/action states, derived overdue, and closure or risk acceptance only"
                + " where the matching append-only decision exists. Plan created, action"
                + " created, action completed, finding closed, and risk accepted stay separate.",
            "Findings have no closed state in this platform; closure lives in the remediation"
                + " decision. Completed actions never auto-close a plan or resolve a finding."),
        new Capability(
            "Monitoring follow-through",
            "M3.14 monitoring records, reviews, and risk events, linked by instruction target ids"
                + " and explicit event foreign keys",
            "PARTIAL",
            "Actual record status, cadence, owner, derived review overdue, manual review history,"
                + " and explicitly linked risk events with their decisions. Manual observations"
                + " are labelled user-reported; internal events are labelled system-generated"
                + " inside Validexia.",
            "Monitoring is manual/internal record-keeping. There is no external or continuous"
                + " monitoring, and risk events linked only to a remediation plan or finding"
                + " (with no linked monitoring record) cannot be enumerated by an existing read"
                + " path, so they are reported as unavailable rather than guessed."),
        new Capability(
            "Evidence metadata",
            "M3.12 document evidence links and document metadata",
            "SUPPORTED",
            "Which documents are actively linked to the package and to each linked domain record,"
                + " with file metadata, recorded SHA-256 where the read path exposes it, and"
                + " processing availability. Unlinked package evidence history is retained.",
            "A link is supporting material, never proof an outcome occurred. No document copies,"
                + " content, or storage keys are exposed."),
        new Capability(
            "Effectiveness (documented change)",
            "Explicit before/after records tied to the decision",
            "UNSUPPORTED",
            "Nothing today: no source record documents a before condition and an after condition"
                + " with a reliable relationship to this decision, so effectiveness is"
                + " INSUFFICIENT_EVIDENCE once execution has succeeded and NOT_ASSESSED before"
                + " that. DOCUMENTED_POSITIVE_CHANGE / NO_CHANGE / NEGATIVE_CHANGE are never"
                + " manufactured.",
            "Completion, closure, risk acceptance, evidence attachment, approval, monitoring"
                + " review outcomes, and instruction success are not effectiveness evidence."),
        new Capability(
            "Human effectiveness assessment (M3.21)",
            "Outcome assessments with independent review, displayed separately below",
            "PARTIAL",
            "A human assessor's structured observation (baseline/current sources, M3.12 evidence,"
                + " limitations) and proposed conclusion, plus the independent reviewer's"
                + " decision on the exact submitted version. An approved conclusion is a human"
                + " conclusion, shown separately from the derived outcomes.",
            "The assessment never rewrites execution or operational states, evidence presence is"
                + " not proof, and approval establishes no causality."),
        new Capability(
            "Causal attribution",
            "Explicit causal evidence plus an independent decision",
            "UNSUPPORTED",
            "Nothing today: causal attribution is always NOT_ESTABLISHED. A change recorded after"
                + " a decision is not established as caused by it.",
            "No causal score, confidence, probability, risk-reduction percentage, financial"
                + " avoided-loss, ROI, vendor-safety, or predictive ranking is produced."),
        new Capability(
            "External state verification",
            "External systems, scanning, or third-party confirmation",
            "UNSUPPORTED",
            "Nothing: the review reconciles records inside Validexia only and never claims the"
                + " outside world matches them.",
            "No external monitoring, ingestion, polling, AI evaluation, or live call exists in"
                + " this review."));
  }

  /** Full read-only review for one package in the caller's tenant; 404 outside it. */
  public Review review(UUID tenantId, UUID userId, UUID packageId) {
    return assemble(tenantId, userId, packageId).review();
  }

  /** Overview projection of the same read-only assembly. */
  public Overview overview(UUID tenantId, UUID userId, UUID packageId) {
    Review review = assemble(tenantId, userId, packageId).review();
    return new Overview(
        review.decisionContext(),
        review.executionSummary(),
        review.outstanding(),
        review.effectiveness(),
        review.assessments(),
        review.assessmentLineage(),
        review.coverage(),
        review.limitations(),
        review.generatedAt());
  }

  /** Bounded page of instruction reconciliation for one package. */
  public InstructionPage instructions(
      UUID tenantId, UUID userId, UUID packageId, int limit, int offset) {
    Assembly assembly = assemble(tenantId, userId, packageId);
    List<InstructionReview> all = assembly.review().instructions();
    int from = Math.min(offset, all.size());
    int to = Math.min(from + limit, all.size());
    return new InstructionPage(
        all.subList(from, to),
        assembly.instructionTotal(),
        limit,
        offset,
        assembly.review().executionSummary().instructionsIncomplete());
  }

  /**
   * Bounded page of append-only execution history for one plan, which must belong to the package; a
   * plan of another package or tenant is the same 404 as a missing one.
   */
  public HistoryPage history(
      UUID tenantId, UUID userId, UUID packageId, UUID planId, int limit, int offset) {
    packages.detail(tenantId, userId, packageId);
    ScenarioExecutionData.Page plans =
        execution.listPlans(
            tenantId, userId, new ScenarioExecutionData.ListQuery(packageId, null, 100, 0));
    boolean belongs = plans.items().stream().anyMatch(plan -> plan.id().equals(planId));
    if (!belongs) {
      throw new ApiException(
          HttpStatus.NOT_FOUND,
          "EXECUTION_PLAN_NOT_FOUND",
          "No execution plan " + planId + " for this package");
    }
    List<ScenarioExecutionData.HistoryEvent> events =
        execution.history(tenantId, userId, planId, limit + 1, offset);
    boolean incomplete = events.size() > limit;
    List<HistoryRef> items =
        events.stream().limit(limit).map(OutcomesReviewService::historyRef).toList();
    return new HistoryPage(planId, items, limit, offset, incomplete);
  }

  // -- Assembly ---------------------------------------------------------------

  private record Assembly(Review review, long instructionTotal) {}

  /** Explicit linkage accumulated for one domain record. */
  private static final class Linkage {
    final Set<UUID> instructionIds = new LinkedHashSet<>();
    final Set<String> bases = new LinkedHashSet<>();
    boolean createdByInstruction;
  }

  private Assembly assemble(UUID tenantId, UUID userId, UUID packageId) {
    ScenarioDecisionData.Detail packageDetail = packages.detail(tenantId, userId, packageId);
    List<String> limitations = new ArrayList<>();
    List<String> unavailable = new ArrayList<>();
    List<OutstandingItem> outstanding = new ArrayList<>();

    // Execution plans and instructions (bounded; incompleteness is explicit).
    ScenarioExecutionData.Page planPage =
        execution.listPlans(
            tenantId, userId, new ScenarioExecutionData.ListQuery(packageId, null, MAX_PLANS, 0));
    boolean plansIncomplete = planPage.total() > planPage.items().size();
    if (plansIncomplete) {
      limitations.add(
          "Only the first "
              + MAX_PLANS
              + " execution plans were reviewed; "
              + planPage.total()
              + " exist for this package.");
    }
    List<ScenarioExecutionData.Instruction> rawInstructions = new ArrayList<>();
    Map<UUID, List<HistoryRef>> historyByInstruction = new LinkedHashMap<>();
    boolean historyIncomplete = false;
    for (ScenarioExecutionData.Plan plan : planPage.items()) {
      ScenarioExecutionData.Detail detail = execution.detail(tenantId, userId, null, plan.id());
      rawInstructions.addAll(detail.instructions());
      if (detail.history().size() >= HISTORY_PER_PLAN) {
        historyIncomplete = true;
      }
      for (ScenarioExecutionData.HistoryEvent event : detail.history()) {
        if (event.instructionId() != null) {
          historyByInstruction
              .computeIfAbsent(event.instructionId(), key -> new ArrayList<>())
              .add(historyRef(event));
        }
      }
    }
    long instructionTotal = rawInstructions.size();
    boolean instructionsIncomplete = instructionTotal > MAX_INSTRUCTIONS || plansIncomplete;
    if (instructionTotal > MAX_INSTRUCTIONS) {
      rawInstructions = new ArrayList<>(rawInstructions.subList(0, MAX_INSTRUCTIONS));
      limitations.add(
          "Only the first "
              + MAX_INSTRUCTIONS
              + " instructions were reconciled; "
              + instructionTotal
              + " exist across the reviewed plans.");
    }
    if (historyIncomplete) {
      limitations.add(
          "Execution history shown per instruction is bounded; use the history endpoint to page"
              + " a plan's full append-only history.");
    }

    // Explicit linkage from instruction targets and results only.
    Map<UUID, Linkage> remediationLinks = new LinkedHashMap<>();
    Map<UUID, Linkage> monitoringLinks = new LinkedHashMap<>();
    Set<UUID> findingIds = new LinkedHashSet<>();
    Set<UUID> createdActionIds = new LinkedHashSet<>();
    Set<UUID> createdReviewIds = new LinkedHashSet<>();
    for (ScenarioExecutionData.Instruction instruction : rawInstructions) {
      if ("REMEDIATION_PLAN".equals(instruction.targetType())) {
        Linkage linkage =
            remediationLinks.computeIfAbsent(instruction.targetId(), key -> new Linkage());
        linkage.instructionIds.add(instruction.id());
        linkage.bases.add("instruction target");
      }
      if ("MONITORING_RECORD".equals(instruction.targetType())) {
        Linkage linkage =
            monitoringLinks.computeIfAbsent(instruction.targetId(), key -> new Linkage());
        linkage.instructionIds.add(instruction.id());
        linkage.bases.add("instruction target");
      }
      if ("ASSESSMENT_FINDING".equals(instruction.targetType())) {
        findingIds.add(instruction.targetId());
      }
      if (instruction.resultId() != null && instruction.resultType() != null) {
        switch (instruction.resultType()) {
          case "REMEDIATION_PLAN" -> {
            Linkage linkage =
                remediationLinks.computeIfAbsent(instruction.resultId(), key -> new Linkage());
            linkage.instructionIds.add(instruction.id());
            linkage.bases.add("instruction result");
            if ("REMEDIATION_PLAN_CREATE".equals(instruction.actionType())) {
              linkage.createdByInstruction = true;
            }
          }
          case "REMEDIATION_ACTION" -> createdActionIds.add(instruction.resultId());
          case "MONITORING_RECORD" -> {
            Linkage linkage =
                monitoringLinks.computeIfAbsent(instruction.resultId(), key -> new Linkage());
            linkage.instructionIds.add(instruction.id());
            linkage.bases.add("instruction result");
          }
          case "MONITORING_REVIEW" -> createdReviewIds.add(instruction.resultId());
          default -> {
            // An unknown result type is reported on the instruction, never linked by guessing.
          }
        }
      }
    }

    // Remediation follow-through in actual states.
    List<RemediationReview> remediationReviews = new ArrayList<>();
    Set<UUID> verifiedRemediationPlans = new LinkedHashSet<>();
    Set<UUID> verifiedActions = new LinkedHashSet<>();
    boolean remediationIncomplete = remediationLinks.size() > MAX_DOMAIN_RECORDS;
    int remediationRead = 0;
    for (Map.Entry<UUID, Linkage> entry : remediationLinks.entrySet()) {
      if (remediationRead++ >= MAX_DOMAIN_RECORDS) {
        break;
      }
      UUID planId = entry.getKey();
      RemediationData.Detail detail;
      try {
        detail = remediation.detail(tenantId, userId, planId);
      } catch (ApiException e) {
        if (e.status() == HttpStatus.NOT_FOUND) {
          outstanding.add(
              new OutstandingItem(
                  "LINK_UNVERIFIABLE",
                  "REMEDIATION_PLAN",
                  planId,
                  null,
                  null,
                  "A remediation plan referenced by an instruction target or result could not be"
                      + " verified in this tenant; its state is unavailable, not assumed.",
                  null));
          unavailable.add("Remediation plan " + planId + " could not be verified in this tenant.");
          continue;
        }
        throw e;
      }
      verifiedRemediationPlans.add(planId);
      findingIds.add(detail.plan().findingId());
      detail.actions().forEach(action -> verifiedActions.add(action.id()));
      remediationReviews.add(remediationReview(detail, entry.getValue(), createdActionIds));
    }
    if (remediationIncomplete) {
      limitations.add(
          "Only the first "
              + MAX_DOMAIN_RECORDS
              + " linked remediation plans were reviewed; "
              + remediationLinks.size()
              + " are linked.");
    }

    // Monitoring follow-through and explicitly linked risk events.
    List<MonitoringReview> monitoringReviews = new ArrayList<>();
    Map<UUID, RiskEventReview> eventsById = new LinkedHashMap<>();
    Set<UUID> verifiedMonitoringRecords = new LinkedHashSet<>();
    Set<UUID> verifiedReviews = new LinkedHashSet<>();
    boolean monitoringIncomplete = monitoringLinks.size() > MAX_DOMAIN_RECORDS;
    boolean eventsIncomplete = false;
    int monitoringRead = 0;
    for (Map.Entry<UUID, Linkage> entry : monitoringLinks.entrySet()) {
      if (monitoringRead++ >= MAX_DOMAIN_RECORDS) {
        break;
      }
      UUID recordId = entry.getKey();
      MonitoringData.RecordDetail detail;
      try {
        detail = monitoring.recordDetail(tenantId, userId, recordId);
      } catch (ApiException e) {
        if (e.status() == HttpStatus.NOT_FOUND) {
          outstanding.add(
              new OutstandingItem(
                  "LINK_UNVERIFIABLE",
                  "MONITORING_RECORD",
                  recordId,
                  null,
                  null,
                  "A monitoring record referenced by an instruction target or result could not be"
                      + " verified in this tenant; its state is unavailable, not assumed.",
                  null));
          unavailable.add(
              "Monitoring record " + recordId + " could not be verified in this tenant.");
          continue;
        }
        throw e;
      }
      verifiedMonitoringRecords.add(recordId);
      detail.reviews().forEach(review -> verifiedReviews.add(review.id()));
      List<RiskEventReview> linkedEvents = new ArrayList<>();
      for (MonitoringData.RiskEvent event : detail.relatedEvents()) {
        String basis = eventLinkageBasis(event, recordId, remediationLinks.keySet(), findingIds);
        if (basis == null) {
          // Same-target events without an explicit foreign key to a reviewed record are not
          // linked by inference.
          continue;
        }
        RiskEventReview existing = eventsById.get(event.id());
        if (existing != null) {
          linkedEvents.add(existing);
          continue;
        }
        if (eventsById.size() >= MAX_EVENTS) {
          eventsIncomplete = true;
          continue;
        }
        RiskEventReview review = riskEventReview(tenantId, userId, event, basis);
        eventsById.put(event.id(), review);
        linkedEvents.add(review);
      }
      monitoringReviews.add(
          monitoringReview(detail, entry.getValue(), createdReviewIds, linkedEvents));
    }
    if (monitoringIncomplete) {
      limitations.add(
          "Only the first "
              + MAX_DOMAIN_RECORDS
              + " linked monitoring records were reviewed; "
              + monitoringLinks.size()
              + " are linked.");
    }
    if (eventsIncomplete) {
      limitations.add(
          "Only the first " + MAX_EVENTS + " explicitly linked risk events were reviewed.");
    }
    if (!remediationLinks.isEmpty() || !findingIds.isEmpty()) {
      unavailable.add(
          "Risk events linked only to a remediation plan or finding, with no linked monitoring"
              + " record, cannot be enumerated by an existing read path; any such events are"
              + " unavailable in this review rather than guessed.");
    }

    // Instruction reconciliation with result verification against the records just read.
    List<InstructionReview> instructions = new ArrayList<>();
    long succeeded = 0;
    long failed = 0;
    long blocked = 0;
    long cancelled = 0;
    long authorizedNotExecuted = 0;
    long executing = 0;
    long unknown = 0;
    for (ScenarioExecutionData.Instruction instruction : rawInstructions) {
      boolean resultVerifiable =
          resultVerifiable(
              instruction,
              verifiedRemediationPlans,
              verifiedActions,
              verifiedMonitoringRecords,
              verifiedReviews);
      InstructionReview review =
          instructionReview(
              instruction,
              resultVerifiable,
              historyByInstruction.getOrDefault(instruction.id(), List.of()));
      instructions.add(review);
      switch (review.classification()) {
        case "SUCCEEDED" -> succeeded++;
        case "FAILED" -> failed++;
        case "BLOCKED" -> blocked++;
        case "CANCELLED" -> cancelled++;
        case "AUTHORIZED_NOT_EXECUTED" -> authorizedNotExecuted++;
        case "EXECUTING" -> executing++;
        default -> unknown++;
      }
      addInstructionOutstanding(outstanding, instruction, review);
    }

    // Decision context with the exact approved version.
    DecisionContext decisionContext = decisionContext(packageDetail, planPage.items(), limitations);

    // Evidence metadata for the package and every linked domain record.
    List<EvidenceRef> evidence = new ArrayList<>();
    boolean[] evidenceIncomplete = {false};
    evidence.addAll(packageEvidence(tenantId, userId, packageDetail, evidenceIncomplete));
    for (RemediationReview plan : remediationReviews) {
      evidence.addAll(
          targetEvidence(tenantId, userId, "REMEDIATION_PLAN", plan.planId(), evidenceIncomplete));
    }
    for (MonitoringReview record : monitoringReviews) {
      evidence.addAll(
          targetEvidence(
              tenantId, userId, "MONITORING_RECORD", record.recordId(), evidenceIncomplete));
    }
    for (RiskEventReview event : eventsById.values()) {
      evidence.addAll(
          targetEvidence(tenantId, userId, "RISK_EVENT", event.id(), evidenceIncomplete));
    }
    if (evidenceIncomplete[0]) {
      limitations.add(
          "Evidence lists are bounded to "
              + MAX_EVIDENCE_PER_TARGET
              + " documents per record; at least one record has more.");
    }

    // Outstanding operational items from actual domain states.
    addOperationalOutstanding(
        outstanding,
        decisionContext,
        planPage,
        remediationReviews,
        monitoringReviews,
        eventsById.values());
    boolean outstandingIncomplete = outstanding.size() > MAX_OUTSTANDING;
    if (outstandingIncomplete) {
      outstanding = new ArrayList<>(outstanding.subList(0, MAX_OUTSTANDING));
      limitations.add("Outstanding items are bounded to the first " + MAX_OUTSTANDING + ".");
    }

    // Human outcome assessments (M3.21), displayed separately: they never
    // feed the derived effectiveness classification below.
    OutcomeAssessmentData.Page assessmentPage =
        outcomeAssessments.list(
            tenantId, userId, new OutcomeAssessmentData.ListQuery(packageId, null, null, 100, 0));
    java.util.Map<UUID, OutcomeAssessmentData.Assessment> assessmentsById =
        assessmentPage.items().stream()
            .collect(
                java.util.stream.Collectors.toMap(
                    OutcomeAssessmentData.Assessment::id, item -> item));
    List<AssessmentSummary> assessments =
        assessmentPage.items().stream()
            .map(item -> assessmentSummary(item, assessmentsById))
            .toList();
    AssessmentLineage assessmentLineage = assessmentLineage(assessmentPage.items());
    if (assessmentPage.total() > assessments.size()) {
      limitations.add(
          "Only the first "
              + assessments.size()
              + " outcome assessments were shown; "
              + assessmentPage.total()
              + " exist for this package.");
    }

    Effectiveness effectiveness =
        effectiveness(
            decisionContext, instructions, remediationReviews, monitoringReviews, outstanding);
    if (!"DOCUMENTED_POSITIVE_CHANGE".equals(effectiveness.classification())
        && !"NO_CHANGE".equals(effectiveness.classification())
        && !"NEGATIVE_CHANGE".equals(effectiveness.classification())) {
      // Effectiveness unknown is itself outstanding and is never omitted.
      if (outstanding.size() < MAX_OUTSTANDING) {
        outstanding.add(
            new OutstandingItem(
                "EFFECTIVENESS_NOT_ESTABLISHABLE",
                "SCENARIO_DECISION_PACKAGE",
                packageId,
                null,
                null,
                "Effectiveness is "
                    + effectiveness.classification()
                    + " and causal attribution is NOT_ESTABLISHED: no explicit before/after"
                    + " record tied to this decision exists.",
                null));
      }
    }

    limitations.addAll(staticLimitations());

    ExecutionSummary executionSummary =
        new ExecutionSummary(
            planPage.items().size(),
            plansIncomplete,
            planPage.items().stream().map(OutcomesReviewService::planSummary).toList(),
            instructionTotal,
            succeeded,
            failed,
            blocked,
            cancelled,
            authorizedNotExecuted,
            executing,
            unknown,
            instructionsIncomplete);

    List<CoverageSection> sections = new ArrayList<>();
    sections.add(
        new CoverageSection(
            "decision_context",
            decisionContext.versions().size(),
            (long) decisionContext.versions().size(),
            false,
            "Every submission version and package decision."));
    sections.add(
        new CoverageSection(
            "execution_plans",
            planPage.items().size(),
            planPage.total(),
            plansIncomplete,
            "Execution plans bound to this package."));
    sections.add(
        new CoverageSection(
            "instructions",
            instructions.size(),
            instructionTotal,
            instructionsIncomplete,
            "Instructions reconciled against actual states; history per instruction is bounded"
                + (historyIncomplete ? " and at least one plan reached the bound." : ".")));
    sections.add(
        new CoverageSection(
            "remediation",
            remediationReviews.size(),
            (long) remediationLinks.size(),
            remediationIncomplete,
            "Remediation plans linked by explicit instruction target/result ids only."));
    sections.add(
        new CoverageSection(
            "monitoring",
            monitoringReviews.size(),
            (long) monitoringLinks.size(),
            monitoringIncomplete,
            "Monitoring records linked by explicit instruction target/result ids only;"
                + " manual/internal monitoring, no external monitoring."));
    sections.add(
        new CoverageSection(
            "risk_events",
            eventsById.size(),
            null,
            eventsIncomplete,
            "Risk events linked by monitoring_id, remediation_plan_id, or finding_id foreign keys"
                + " only; same-target events without such a link are excluded."));
    sections.add(
        new CoverageSection(
            "evidence",
            evidence.size(),
            null,
            evidenceIncomplete[0],
            "Active evidence links for the package and linked records, plus unlinked package"
                + " evidence history. Linked is not proof."));
    sections.add(
        new CoverageSection(
            "outcome_assessments",
            assessments.size(),
            assessmentPage.total(),
            assessmentPage.total() > assessments.size(),
            "Human outcome assessments for this package, separate from derived outcomes;"
                + " causal attribution NOT_ESTABLISHED."));
    sections.add(
        new CoverageSection(
            "outstanding",
            outstanding.size(),
            null,
            outstandingIncomplete,
            "Outstanding, unknown, and unverifiable items, each linked to its source record."));
    boolean complete =
        sections.stream().noneMatch(CoverageSection::incomplete)
            && outstanding.stream().noneMatch(item -> "LINK_UNVERIFIABLE".equals(item.type()));
    Coverage coverage = new Coverage(sections, unavailable, complete);

    return new Assembly(
        new Review(
            decisionContext,
            executionSummary,
            instructions,
            remediationReviews,
            monitoringReviews,
            List.copyOf(eventsById.values()),
            evidence,
            outstanding,
            effectiveness,
            assessments,
            assessmentLineage,
            coverage,
            limitations,
            Instant.now()),
        instructionTotal);
  }

  /**
   * Latest-submitted vs latest-approved vs previous-approved vs pending, derived from the same
   * bounded assessment read and labelled distinctly; nothing here mutates any assessment.
   */
  private static AssessmentLineage assessmentLineage(List<OutcomeAssessmentData.Assessment> items) {
    UUID latestSubmitted =
        items.stream()
            .filter(item -> item.submittedAt() != null && !"WITHDRAWN".equals(item.status()))
            .max(java.util.Comparator.comparing(OutcomeAssessmentData.Assessment::submittedAt))
            .map(OutcomeAssessmentData.Assessment::id)
            .orElse(null);
    List<OutcomeAssessmentData.Assessment> approved =
        items.stream()
            .filter(item -> "APPROVED".equals(item.status()) && item.latestDecidedAt() != null)
            .sorted(
                java.util.Comparator.comparing(OutcomeAssessmentData.Assessment::latestDecidedAt))
            .toList();
    return new AssessmentLineage(
        latestSubmitted,
        approved.isEmpty() ? null : approved.get(approved.size() - 1).id(),
        approved.size() < 2 ? null : approved.get(approved.size() - 2).id(),
        items.stream()
            .filter(item -> "SUBMITTED".equals(item.status()))
            .map(OutcomeAssessmentData.Assessment::id)
            .toList(),
        items.stream()
            .filter(item -> "REJECTED".equals(item.status()) || "WITHDRAWN".equals(item.status()))
            .map(OutcomeAssessmentData.Assessment::id)
            .toList(),
        "Latest submitted and latest approved are distinct: a pending follow-up never displaces"
            + " the latest approved conclusion, a draft or withdrawn assessment is never an"
            + " approved conclusion, and a follow-up's existence never invalidates an earlier"
            + " approval. Causal attribution remains NOT_ESTABLISHED.");
  }

  private static AssessmentSummary assessmentSummary(
      OutcomeAssessmentData.Assessment assessment,
      java.util.Map<UUID, OutcomeAssessmentData.Assessment> assessmentsById) {
    List<String> limitations = new ArrayList<>();
    JsonNode limitationNode = assessment.content().get("limitations");
    if (limitationNode != null && limitationNode.isArray()) {
      limitationNode.forEach(item -> limitations.add(item.asText()));
    }
    JsonNode noteNode = assessment.content().get("limitationNote");
    boolean approved = "APPROVED".equals(assessment.status());
    return new AssessmentSummary(
        assessment.id(),
        assessment.executionPlanId(),
        assessment.approvedSubmissionVersion(),
        assessment.scopeType(),
        assessment.status(),
        assessment.submissionVersion(),
        assessment.assessorUserId(),
        assessment.submittedByUserId(),
        assessment.submittedAt(),
        assessment.observedClassification(),
        assessment.conclusion(),
        approved ? assessment.conclusion() : null,
        assessment.latestDecidedByUserId(),
        assessment.latestDecidedAt(),
        assessment.latestDecisionType(),
        assessment.evidenceCount(),
        assessment.parentAssessmentId(),
        assessment.parentSubmissionVersion(),
        assessment.followUpTrigger(),
        assessment.followUpReason(),
        evidenceAddedCount(assessment, assessmentsById),
        limitations,
        noteNode == null || noteNode.isNull() ? null : noteNode.asText(),
        assessment.causalAttribution(),
        assessment.createdAt(),
        assessment.updatedAt());
  }

  /** Derived evidence additions vs the parent in this read; null when the parent is outside it. */
  private static @org.jspecify.annotations.Nullable Long evidenceAddedCount(
      OutcomeAssessmentData.Assessment assessment,
      java.util.Map<UUID, OutcomeAssessmentData.Assessment> assessmentsById) {
    if (assessment.parentAssessmentId() == null) {
      return null;
    }
    OutcomeAssessmentData.Assessment parent = assessmentsById.get(assessment.parentAssessmentId());
    if (parent == null) {
      return null;
    }
    return assessment.evidenceDocumentIds().stream()
        .filter(id -> !parent.evidenceDocumentIds().contains(id))
        .count();
  }

  private static List<String> staticLimitations() {
    return List.of(
        "This review is read-only and derived: it changes no package, instruction, remediation,"
            + " monitoring, risk-event, evidence, or audit record.",
        "Execution outcome, operational outcome, effectiveness evidence, and causal attribution"
            + " are separate: a succeeded instruction, a completed action, a closed plan, an"
            + " accepted risk, a recorded review, attached evidence, and an approved package are"
            + " each reported as what they are and none is presented as proof of effectiveness.",
        "Linkage is explicit only (instruction target/result ids and risk-event foreign keys)."
            + " Records that cannot be linked that way are unavailable in this review, even if"
            + " their text looks related.",
        "Monitoring is manual/internal record-keeping inside Validexia. No external or continuous"
            + " monitoring is enabled or claimed, and manual observations are user-reported.",
        "No score, percentage, probability, risk-reduction figure, financial avoided-loss, ROI,"
            + " confidence value, vendor-safety claim, or predictive ranking is produced.",
        "The comparison snapshot is historical preparation material captured when the package was"
            + " created; it is not recalculated and is not a before/after effectiveness baseline.",
        "Human outcome assessments (M3.21) are shown separately from these derived outcomes: an"
            + " approved effectiveness conclusion is an independent reviewer's human conclusion,"
            + " not an execution result, and it changes no operational record. Causal"
            + " attribution remains NOT_ESTABLISHED.",
        "Follow-up reassessments (M3.23) link to the exact earlier submitted version they"
            + " revisit and never rewrite it: the latest approved conclusion stands until a"
            + " follow-up is itself independently approved, and a pending follow-up is labelled"
            + " pending, never as an approved conclusion.");
  }

  // -- Decision context ---------------------------------------------------------

  private DecisionContext decisionContext(
      ScenarioDecisionData.Detail detail,
      List<ScenarioExecutionData.Plan> plans,
      List<String> limitations) {
    ScenarioDecisionData.Package pkg = detail.decisionPackage();
    List<ScenarioDecisionData.Decision> approvals =
        detail.decisions().stream()
            .filter(decision -> "APPROVE_PREPARATION".equals(decision.decisionType()))
            .toList();

    Integer approvedVersion = null;
    UUID approvalDecisionId = null;
    if (!plans.isEmpty()) {
      Set<String> bindings = new LinkedHashSet<>();
      for (ScenarioExecutionData.Plan plan : plans) {
        bindings.add(plan.approvedSubmissionVersion() + ":" + plan.approvalDecisionId());
      }
      ScenarioExecutionData.Plan bindingPlan =
          plans.stream()
              .max(Comparator.comparingInt(ScenarioExecutionData.Plan::approvedSubmissionVersion))
              .orElseThrow();
      approvedVersion = bindingPlan.approvedSubmissionVersion();
      approvalDecisionId = bindingPlan.approvalDecisionId();
      if (bindings.size() > 1) {
        limitations.add(
            "Execution plans for this package bind different approved versions or approval"
                + " decisions; each plan summary carries its own binding and the decision context"
                + " names the highest approved version.");
      }
    } else if (!approvals.isEmpty()) {
      ScenarioDecisionData.Decision latest =
          approvals.stream()
              .max(Comparator.comparing(ScenarioDecisionData.Decision::decidedAt))
              .orElseThrow();
      approvedVersion = latest.submissionVersion();
      approvalDecisionId = latest.id();
    }

    ScenarioDecisionData.Decision approval = null;
    for (ScenarioDecisionData.Decision decision : detail.decisions()) {
      if (decision.id().equals(approvalDecisionId)) {
        approval = decision;
      }
    }
    if (approvalDecisionId != null && approval == null) {
      limitations.add(
          "The approval decision bound to the execution plan(s) could not be read back from the"
              + " package decision history; the binding ids are still reported exactly.");
    }

    Integer approved = approvedVersion;
    List<SubmissionRef> versions =
        detail.versions().stream()
            .map(
                version ->
                    new SubmissionRef(
                        version.id(),
                        version.submissionVersion(),
                        version.title(),
                        version.proposedDisposition(),
                        version.summary(),
                        version.rationale(),
                        evidenceFileNames(version.evidenceRefs()),
                        version.submittedByUserId(),
                        version.submittedAt(),
                        approved != null && version.submissionVersion() == approved))
            .toList();
    SubmissionRef approvedRef =
        versions.stream().filter(SubmissionRef::approvedVersion).findFirst().orElse(null);
    if (approved != null && approvedRef == null) {
      limitations.add(
          "The approved submission version "
              + approved
              + " has no readable frozen version record; the approval binding is still reported"
              + " exactly and the version content is unavailable, not reconstructed.");
    }
    if (approved != null
        && versions.stream().anyMatch(version -> version.submissionVersion() > approved)) {
      limitations.add(
          "Newer submission versions exist after the approved version "
              + approved
              + "; they do not replace the approved version this review is bound to.");
    }

    return new DecisionContext(
        pkg.id(),
        pkg.title(),
        pkg.description(),
        pkg.status(),
        approvalDecisionId != null ? "ELIGIBLE" : "NOT_APPROVED",
        pkg.proposedDisposition(),
        pkg.ownerUserId(),
        pkg.reviewerUserId(),
        comparisonRef(pkg),
        approvedVersion,
        approvalDecisionId,
        approval == null ? null : approval.decidedByUserId(),
        approval == null ? null : approval.decidedAt(),
        approval == null ? null : approval.reason(),
        approvedRef,
        versions,
        detail.decisions().stream()
            .map(
                decision ->
                    new PackageDecisionRef(
                        decision.id(),
                        decision.decisionType(),
                        decision.reason(),
                        decision.decidedByUserId(),
                        decision.decidedAt(),
                        decision.submissionVersion()))
            .toList(),
        pkg.createdAt(),
        pkg.updatedAt());
  }

  private static ComparisonRef comparisonRef(ScenarioDecisionData.Package pkg) {
    JsonNode snapshot = pkg.comparisonSnapshot();
    UUID comparisonId = null;
    List<ComparisonScenario> scenarios = new ArrayList<>();
    if (snapshot != null && snapshot.isObject()) {
      comparisonId = uuidOrNull(textOrNull(snapshot.get("comparisonId")));
      JsonNode scenarioNodes = snapshot.get("scenarios");
      if (scenarioNodes != null && scenarioNodes.isArray()) {
        for (JsonNode node : scenarioNodes) {
          scenarios.add(
              new ComparisonScenario(
                  textOrNull(node.get("scenarioId")),
                  textOrNull(node.get("scenarioType")),
                  uuidOrNull(textOrNull(node.get("targetId"))),
                  textOrNull(node.get("targetName")),
                  textOrNull(node.get("status"))));
        }
      }
    }
    return new ComparisonRef(comparisonId, pkg.comparisonGeneratedAt(), true, scenarios);
  }

  private static List<String> evidenceFileNames(@Nullable JsonNode evidenceRefs) {
    List<String> names = new ArrayList<>();
    if (evidenceRefs != null && evidenceRefs.isArray()) {
      for (JsonNode ref : evidenceRefs) {
        String name = textOrNull(ref.get("fileName"));
        if (name != null) {
          names.add(name);
        }
      }
    }
    return names;
  }

  // -- Instructions -------------------------------------------------------------

  private static PlanSummary planSummary(ScenarioExecutionData.Plan plan) {
    return new PlanSummary(
        plan.id(),
        plan.status(),
        plan.approvedSubmissionVersion(),
        plan.approvalDecisionId(),
        plan.createdByUserId(),
        plan.cancelledByUserId(),
        plan.cancelledAt(),
        plan.cancelReason(),
        plan.instructionTotal(),
        plan.instructionProposed(),
        plan.instructionAuthorized(),
        plan.instructionSucceeded(),
        plan.instructionFailed(),
        plan.instructionBlocked(),
        plan.instructionCancelled(),
        plan.createdAt(),
        plan.updatedAt());
  }

  private static boolean resultVerifiable(
      ScenarioExecutionData.Instruction instruction,
      Set<UUID> remediationPlans,
      Set<UUID> actions,
      Set<UUID> monitoringRecords,
      Set<UUID> reviews) {
    if (instruction.resultId() == null || instruction.resultType() == null) {
      return false;
    }
    return switch (instruction.resultType()) {
      case "REMEDIATION_PLAN" -> remediationPlans.contains(instruction.resultId());
      case "REMEDIATION_ACTION" -> actions.contains(instruction.resultId());
      case "MONITORING_RECORD" -> monitoringRecords.contains(instruction.resultId());
      case "MONITORING_REVIEW" -> reviews.contains(instruction.resultId());
      default -> false;
    };
  }

  private static InstructionReview instructionReview(
      ScenarioExecutionData.Instruction instruction,
      boolean resultVerifiable,
      List<HistoryRef> history) {
    String classification;
    String note;
    switch (instruction.status()) {
      case "SUCCEEDED" -> {
        if (instruction.resultId() == null || instruction.resultType() == null) {
          classification = "UNKNOWN";
          note =
              "Recorded as succeeded but no result reference exists, so the outcome cannot be"
                  + " reconciled and is reported as unknown.";
        } else {
          classification = "SUCCEEDED";
          note =
              resultVerifiable
                  ? "Executed and the recorded result record was verified in this tenant."
                  : "Executed, but the recorded result record could not be verified in this"
                      + " tenant; the result reference is reported exactly and flagged"
                      + " unverifiable.";
        }
      }
      case "FAILED" -> {
        classification = "FAILED";
        note = "Execution was attempted and the domain operation refused; see failure code.";
      }
      case "BLOCKED" -> {
        classification = "BLOCKED";
        note = "Execution was blocked by a precondition; nothing was executed.";
      }
      case "CANCELLED" -> {
        classification = "CANCELLED";
        note = "Cancelled before execution; succeeded instructions can never be cancelled.";
      }
      case "AUTHORIZED" -> {
        classification = "AUTHORIZED_NOT_EXECUTED";
        note = "Authorized by a manager but not executed. Authorization is not success.";
      }
      case "EXECUTING" -> {
        classification = "EXECUTING";
        note = "Recorded as executing; no outcome is established yet.";
      }
      case "PROPOSED" -> {
        classification = "UNKNOWN";
        note =
            "Proposed only: not authorized and not executed, so no execution outcome exists to"
                + " report.";
      }
      default -> {
        classification = "UNKNOWN";
        note = "Unrecognized instruction state '" + instruction.status() + "'; reported unknown.";
      }
    }
    Map<String, String> parameters = new LinkedHashMap<>();
    List<String> redacted = new ArrayList<>();
    if (instruction.parameters() != null && instruction.parameters().isObject()) {
      instruction
          .parameters()
          .properties()
          .forEach(
              entry -> {
                if (SAFE_PARAMETER_KEYS.contains(entry.getKey())) {
                  parameters.put(entry.getKey(), entry.getValue().asText());
                } else {
                  redacted.add(entry.getKey());
                }
              });
    }
    return new InstructionReview(
        instruction.id(),
        instruction.planId(),
        instruction.actionType(),
        instruction.targetType(),
        instruction.targetId(),
        parameters,
        redacted,
        instruction.status(),
        classification,
        note,
        instruction.createdByUserId(),
        instruction.createdAt(),
        instruction.authorizedByUserId(),
        instruction.authorizedAt(),
        instruction.executedByUserId(),
        instruction.executedAt(),
        instruction.attemptCount(),
        instruction.failureCode(),
        instruction.failureDescription(),
        instruction.resultType(),
        instruction.resultId(),
        safeMap(instruction.resultSummary(), SAFE_RESULT_KEYS),
        resultVerifiable,
        instruction.cancelledByUserId(),
        instruction.cancelledAt(),
        instruction.cancelReason(),
        history);
  }

  private static void addInstructionOutstanding(
      List<OutstandingItem> outstanding,
      ScenarioExecutionData.Instruction instruction,
      InstructionReview review) {
    switch (instruction.status()) {
      case "PROPOSED" ->
          outstanding.add(
              new OutstandingItem(
                  "PROPOSED_NOT_AUTHORIZED",
                  "SCENARIO_EXECUTION_INSTRUCTION",
                  instruction.id(),
                  instruction.planId(),
                  instruction.id(),
                  "Instruction "
                      + instruction.actionType()
                      + " is proposed but not authorized; it has not executed.",
                  instruction.createdAt()));
      case "AUTHORIZED" ->
          outstanding.add(
              new OutstandingItem(
                  "AUTHORIZED_NOT_EXECUTED",
                  "SCENARIO_EXECUTION_INSTRUCTION",
                  instruction.id(),
                  instruction.planId(),
                  instruction.id(),
                  "Instruction "
                      + instruction.actionType()
                      + " is authorized but not executed. Authorization is not success.",
                  instruction.authorizedAt()));
      case "FAILED" ->
          outstanding.add(
              new OutstandingItem(
                  "INSTRUCTION_FAILED",
                  "SCENARIO_EXECUTION_INSTRUCTION",
                  instruction.id(),
                  instruction.planId(),
                  instruction.id(),
                  "Instruction "
                      + instruction.actionType()
                      + " failed"
                      + (instruction.failureCode() == null
                          ? "."
                          : " (" + instruction.failureCode() + ")."),
                  instruction.executedAt()));
      case "BLOCKED" ->
          outstanding.add(
              new OutstandingItem(
                  "INSTRUCTION_BLOCKED",
                  "SCENARIO_EXECUTION_INSTRUCTION",
                  instruction.id(),
                  instruction.planId(),
                  instruction.id(),
                  "Instruction "
                      + instruction.actionType()
                      + " is blocked"
                      + (instruction.failureCode() == null
                          ? "."
                          : " (" + instruction.failureCode() + ")."),
                  instruction.executedAt()));
      case "EXECUTING" ->
          outstanding.add(
              new OutstandingItem(
                  "INSTRUCTION_EXECUTING",
                  "SCENARIO_EXECUTION_INSTRUCTION",
                  instruction.id(),
                  instruction.planId(),
                  instruction.id(),
                  "Instruction "
                      + instruction.actionType()
                      + " is recorded as executing; its outcome is not established.",
                  instruction.executedAt()));
      case "SUCCEEDED" -> {
        if (instruction.resultId() == null || instruction.resultType() == null) {
          outstanding.add(
              new OutstandingItem(
                  "RESULT_MISSING",
                  "SCENARIO_EXECUTION_INSTRUCTION",
                  instruction.id(),
                  instruction.planId(),
                  instruction.id(),
                  "Instruction is recorded as succeeded but carries no result reference to"
                      + " reconcile against.",
                  instruction.executedAt()));
        } else if (!review.resultVerifiable()) {
          outstanding.add(
              new OutstandingItem(
                  "LINK_UNVERIFIABLE",
                  instruction.resultType(),
                  instruction.resultId(),
                  instruction.planId(),
                  instruction.id(),
                  "The result record of a succeeded instruction could not be verified in this"
                      + " tenant; its current state is unavailable, not assumed.",
                  instruction.executedAt()));
        }
      }
      default -> {
        // Cancelled and unknown states are reconciled on the instruction itself.
      }
    }
  }

  private static HistoryRef historyRef(ScenarioExecutionData.HistoryEvent event) {
    return new HistoryRef(
        event.id(),
        event.planId(),
        event.instructionId(),
        event.eventType(),
        event.actorUserId(),
        safeMap(event.details(), SAFE_HISTORY_KEYS),
        event.createdAt());
  }

  // -- Domain follow-through ------------------------------------------------------

  private static RemediationReview remediationReview(
      RemediationData.Detail detail, Linkage linkage, Set<UUID> createdActionIds) {
    RemediationData.Plan plan = detail.plan();
    List<RemediationDecisionRef> decisions =
        detail.decisions().stream()
            .map(
                decision ->
                    new RemediationDecisionRef(
                        decision.id(),
                        decision.decisionType(),
                        decision.reason(),
                        decision.decidedByUserId(),
                        decision.decidedAt(),
                        decision.submissionVersion(),
                        decision.previousDecisionId()))
            .toList();
    String latestDecision =
        decisions.isEmpty() ? null : decisions.get(decisions.size() - 1).decisionType();
    return new RemediationReview(
        plan.id(),
        String.join(" + ", linkage.bases),
        List.copyOf(linkage.instructionIds),
        plan.findingId(),
        plan.findingTitle(),
        plan.findingStatus(),
        plan.severity(),
        plan.assessmentId(),
        plan.vendorId(),
        plan.title(),
        plan.description(),
        plan.status(),
        plan.ownerUserId(),
        plan.dueDate(),
        plan.overdue(),
        plan.createdByUserId(),
        plan.createdAt(),
        plan.updatedAt(),
        plan.cycle(),
        linkage.createdByInstruction,
        plan.actionTotal(),
        plan.actionCompleted(),
        plan.actionBlocked(),
        detail.actions().stream()
            .map(
                action ->
                    new RemediationActionRef(
                        action.id(),
                        action.title(),
                        action.description(),
                        action.status(),
                        action.ownerUserId(),
                        action.dueDate(),
                        action.overdue(),
                        action.createdByUserId(),
                        action.createdAt(),
                        action.updatedAt(),
                        createdActionIds.contains(action.id())))
            .toList(),
        decisions,
        "CLOSED".equals(plan.status()) && "CLOSE_COMPLETED".equals(latestDecision),
        "RISK_ACCEPTED".equals(plan.status()) && "ACCEPT_RISK".equals(latestDecision),
        plan.evidenceCount());
  }

  private static MonitoringReview monitoringReview(
      MonitoringData.RecordDetail detail,
      Linkage linkage,
      Set<UUID> createdReviewIds,
      List<RiskEventReview> linkedEvents) {
    MonitoringData.Record record = detail.record();
    return new MonitoringReview(
        record.id(),
        String.join(" + ", linkage.bases),
        List.copyOf(linkage.instructionIds),
        record.targetType(),
        record.targetId(),
        record.targetLabel(),
        record.ownerUserId(),
        record.status(),
        record.cadence(),
        record.lastReviewedAt(),
        record.nextReviewAt(),
        record.overdue(),
        "MANUAL_INTERNAL",
        record.createdByUserId(),
        record.createdAt(),
        record.updatedAt(),
        detail.reviews().stream()
            .map(
                review ->
                    new MonitoringReviewRef(
                        review.id(),
                        review.outcome(),
                        review.notes(),
                        review.reviewedByUserId(),
                        review.reviewedAt(),
                        createdReviewIds.contains(review.id())))
            .toList(),
        linkedEvents,
        record.evidenceCount());
  }

  private static @Nullable String eventLinkageBasis(
      MonitoringData.RiskEvent event,
      UUID monitoringRecordId,
      Set<UUID> remediationPlanIds,
      Set<UUID> findingIds) {
    List<String> bases = new ArrayList<>();
    if (monitoringRecordId.equals(event.monitoringId())) {
      bases.add("monitoring_id foreign key");
    }
    if (event.remediationPlanId() != null
        && remediationPlanIds.contains(event.remediationPlanId())) {
      bases.add("remediation_plan_id foreign key");
    }
    if (event.findingId() != null && findingIds.contains(event.findingId())) {
      bases.add("finding_id foreign key");
    }
    return bases.isEmpty() ? null : String.join(" + ", bases);
  }

  private RiskEventReview riskEventReview(
      UUID tenantId, UUID userId, MonitoringData.RiskEvent event, String basis) {
    List<RiskEventDecisionRef> decisions =
        monitoring.eventDecisions(tenantId, userId, event.id()).stream()
            .map(
                decision ->
                    new RiskEventDecisionRef(
                        decision.id(),
                        decision.decisionType(),
                        decision.reason(),
                        decision.decidedByUserId(),
                        decision.decidedAt(),
                        decision.submissionVersion(),
                        decision.previousStatus(),
                        decision.previousDecisionId()))
            .toList();
    boolean unresolved = Set.of("NEW", "TRIAGED", "IN_REVIEW").contains(event.status());
    return new RiskEventReview(
        event.id(),
        basis,
        event.title(),
        event.description(),
        event.eventType(),
        event.severity(),
        event.status(),
        unresolved,
        event.sourceType(),
        event.sourceAction(),
        event.targetType(),
        event.targetId(),
        event.targetLabel(),
        event.monitoringId(),
        event.findingId(),
        event.remediationPlanId(),
        event.ownerUserId(),
        event.reporterUserId(),
        event.detectedAt(),
        event.observedAt(),
        event.evidenceCount(),
        decisions,
        event.createdAt(),
        event.updatedAt());
  }

  // -- Evidence -------------------------------------------------------------------

  private List<EvidenceRef> packageEvidence(
      UUID tenantId, UUID userId, ScenarioDecisionData.Detail detail, boolean[] incomplete) {
    DocumentData.PageResult page =
        documents.listDocuments(
            tenantId,
            userId,
            new DocumentData.ListQuery(
                null,
                null,
                null,
                null,
                null,
                null,
                "SCENARIO_DECISION_PACKAGE",
                detail.decisionPackage().id(),
                MAX_EVIDENCE_PER_TARGET,
                0));
    if (page.total() > page.items().size()) {
      incomplete[0] = true;
    }
    Map<UUID, DocumentData.View> views = new LinkedHashMap<>();
    page.items().forEach(view -> views.put(view.id(), view));
    List<EvidenceRef> refs = new ArrayList<>();
    for (ScenarioDecisionData.Evidence evidence : detail.evidence()) {
      DocumentData.View view = views.get(evidence.documentId());
      boolean active = evidence.unlinkedAt() == null;
      refs.add(
          new EvidenceRef(
              "SCENARIO_DECISION_PACKAGE",
              detail.decisionPackage().id(),
              evidence.linkId(),
              evidence.documentId(),
              evidence.fileName(),
              evidence.fileType(),
              evidence.fileSize(),
              view == null ? null : view.sha256(),
              evidence.processingStatus(),
              "Ready".equals(evidence.processingStatus()),
              evidence.linkedByUserId(),
              evidence.linkedAt(),
              evidence.unlinkedAt(),
              active));
    }
    return refs;
  }

  private List<EvidenceRef> targetEvidence(
      UUID tenantId, UUID userId, String targetType, UUID targetId, boolean[] incomplete) {
    DocumentData.PageResult page =
        documents.listDocuments(
            tenantId,
            userId,
            new DocumentData.ListQuery(
                null,
                null,
                null,
                null,
                null,
                null,
                targetType,
                targetId,
                MAX_EVIDENCE_PER_TARGET,
                0));
    if (page.total() > page.items().size()) {
      incomplete[0] = true;
    }
    return page.items().stream()
        .map(
            view ->
                new EvidenceRef(
                    targetType,
                    targetId,
                    null,
                    view.id(),
                    view.fileName(),
                    view.fileType(),
                    view.fileSize(),
                    view.sha256(),
                    view.processingStatus(),
                    "Ready".equals(view.processingStatus()),
                    null,
                    null,
                    null,
                    true))
        .toList();
  }

  // -- Outstanding and effectiveness ------------------------------------------------

  private static void addOperationalOutstanding(
      List<OutstandingItem> outstanding,
      DecisionContext decisionContext,
      ScenarioExecutionData.Page planPage,
      List<RemediationReview> remediationReviews,
      List<MonitoringReview> monitoringReviews,
      java.util.Collection<RiskEventReview> events) {
    if ("NOT_APPROVED".equals(decisionContext.eligibility())) {
      outstanding.add(
          new OutstandingItem(
              "PACKAGE_NOT_APPROVED",
              "SCENARIO_DECISION_PACKAGE",
              decisionContext.packageId(),
              null,
              null,
              "The package has no approval decision, so no execution plan can exist and no"
                  + " execution outcome is established. Approval of preparation would still not"
                  + " authorize execution.",
              null));
    } else if (planPage.items().isEmpty()) {
      outstanding.add(
          new OutstandingItem(
              "NO_EXECUTION_PLAN",
              "SCENARIO_DECISION_PACKAGE",
              decisionContext.packageId(),
              null,
              null,
              "The package is approved but no execution plan follows it through yet; approval"
                  + " alone executed nothing.",
              decisionContext.approvedAt()));
    }
    for (ScenarioExecutionData.Plan plan : planPage.items()) {
      if (!Set.of("COMPLETED", "CANCELLED").contains(plan.status())) {
        outstanding.add(
            new OutstandingItem(
                "PLAN_INCOMPLETE",
                "SCENARIO_EXECUTION_PLAN",
                plan.id(),
                plan.id(),
                null,
                "Execution plan is " + plan.status() + ", not completed or cancelled.",
                plan.createdAt()));
      }
      if (plan.instructionTotal() == 0 && !"CANCELLED".equals(plan.status())) {
        outstanding.add(
            new OutstandingItem(
                "NO_INSTRUCTIONS",
                "SCENARIO_EXECUTION_PLAN",
                plan.id(),
                plan.id(),
                null,
                "Execution plan has no instructions; nothing has been proposed, authorized, or"
                    + " executed through it.",
                plan.createdAt()));
      }
    }
    for (RemediationReview plan : remediationReviews) {
      if (!Set.of("CLOSED", "RISK_ACCEPTED").contains(plan.status())) {
        outstanding.add(
            new OutstandingItem(
                "REMEDIATION_PLAN_OPEN",
                "REMEDIATION_PLAN",
                plan.planId(),
                null,
                null,
                "Remediation plan '"
                    + plan.title()
                    + "' is "
                    + plan.status()
                    + "; the finding is not closed and risk is not accepted by decision.",
                plan.createdAt()));
      }
      if (plan.overdue()) {
        outstanding.add(
            new OutstandingItem(
                "REMEDIATION_PLAN_OVERDUE",
                "REMEDIATION_PLAN",
                plan.planId(),
                null,
                null,
                "Remediation plan '"
                    + plan.title()
                    + "' is past its due date "
                    + plan.dueDate()
                    + " and not terminal.",
                plan.createdAt()));
      }
      for (RemediationActionRef action : plan.actions()) {
        if (!"COMPLETED".equals(action.status())) {
          outstanding.add(
              new OutstandingItem(
                  "BLOCKED".equals(action.status()) ? "ACTION_BLOCKED" : "ACTION_OPEN",
                  "REMEDIATION_ACTION",
                  action.id(),
                  null,
                  null,
                  "Remediation action '" + action.title() + "' is " + action.status() + ".",
                  action.createdAt()));
        }
        if (action.overdue()) {
          outstanding.add(
              new OutstandingItem(
                  "ACTION_OVERDUE",
                  "REMEDIATION_ACTION",
                  action.id(),
                  null,
                  null,
                  "Remediation action '"
                      + action.title()
                      + "' is past its due date "
                      + action.dueDate()
                      + " and not completed.",
                  action.createdAt()));
        }
      }
      if (plan.evidenceCount() == 0) {
        outstanding.add(
            new OutstandingItem(
                "NO_EVIDENCE_LINKED",
                "REMEDIATION_PLAN",
                plan.planId(),
                null,
                null,
                "No evidence document is actively linked to remediation plan '"
                    + plan.title()
                    + "'. This is reported as missing supporting material, not as failure.",
                null));
      }
    }
    for (MonitoringReview record : monitoringReviews) {
      if (record.overdue()) {
        outstanding.add(
            new OutstandingItem(
                "MONITORING_REVIEW_OVERDUE",
                "MONITORING_RECORD",
                record.recordId(),
                null,
                null,
                "Monitoring review was due "
                    + record.nextReviewAt()
                    + " and the record is still ACTIVE; the review is overdue by the existing"
                    + " derived semantics.",
                record.createdAt()));
      }
      if (record.evidenceCount() == 0) {
        outstanding.add(
            new OutstandingItem(
                "NO_EVIDENCE_LINKED",
                "MONITORING_RECORD",
                record.recordId(),
                null,
                null,
                "No evidence document is actively linked to this monitoring record. This is"
                    + " reported as missing supporting material, not as failure.",
                null));
      }
    }
    for (RiskEventReview event : events) {
      if (event.unresolved()) {
        outstanding.add(
            new OutstandingItem(
                "EVENT_UNRESOLVED",
                "RISK_EVENT",
                event.id(),
                null,
                null,
                "Risk event '"
                    + event.title()
                    + "' is "
                    + event.status()
                    + " ("
                    + event.sourceType()
                    + "); no final decision resolves, accepts, or"
                    + " dismisses it.",
                event.detectedAt()));
      }
      if (event.evidenceCount() == 0) {
        outstanding.add(
            new OutstandingItem(
                "NO_EVIDENCE_LINKED",
                "RISK_EVENT",
                event.id(),
                null,
                null,
                "No evidence document is actively linked to risk event '" + event.title() + "'.",
                null));
      }
    }
  }

  private static Effectiveness effectiveness(
      DecisionContext decisionContext,
      List<InstructionReview> instructions,
      List<RemediationReview> remediationReviews,
      List<MonitoringReview> monitoringReviews,
      List<OutstandingItem> outstanding) {
    List<String> whatChanged = new ArrayList<>();
    for (InstructionReview instruction : instructions) {
      if (!"SUCCEEDED".equals(instruction.classification())) {
        continue;
      }
      Map<String, String> summary = instruction.resultSummary();
      switch (instruction.actionType()) {
        case "REMEDIATION_PLAN_CREATE" ->
            whatChanged.add(
                "A remediation plan was created for finding "
                    + instruction.targetId()
                    + " (plan "
                    + instruction.resultId()
                    + "). Creating a plan is an operational fact, not a resolved finding.");
        case "REMEDIATION_ACTION_CREATE" ->
            whatChanged.add(
                "A remediation action was created on plan "
                    + instruction.targetId()
                    + " (action "
                    + instruction.resultId()
                    + "), born not started.");
        case "REMEDIATION_OWNER_ASSIGN" ->
            whatChanged.add(
                "Remediation plan "
                    + instruction.targetId()
                    + " owner changed from "
                    + summary.getOrDefault("previousOwnerUserId", "unknown")
                    + " to "
                    + summary.getOrDefault("newOwnerUserId", "unknown")
                    + ".");
        case "MONITORING_OWNER_ASSIGN" ->
            whatChanged.add(
                "Monitoring record "
                    + instruction.targetId()
                    + " owner changed from "
                    + summary.getOrDefault("previousOwnerUserId", "unknown")
                    + " to "
                    + summary.getOrDefault("newOwnerUserId", "unknown")
                    + ".");
        case "MONITORING_CADENCE_CHANGE" ->
            whatChanged.add(
                "Monitoring record "
                    + instruction.targetId()
                    + " cadence changed from "
                    + summary.getOrDefault("previousCadence", "unknown")
                    + " to "
                    + summary.getOrDefault("newCadence", "unknown")
                    + "; next review "
                    + summary.getOrDefault("nextReviewAt", "unknown")
                    + ".");
        case "MONITORING_FOLLOW_UP_REVIEW" ->
            whatChanged.add(
                "A manual monitoring review was recorded on record "
                    + instruction.targetId()
                    + " with outcome "
                    + summary.getOrDefault("outcome", "unknown")
                    + ". A review outcome is an observation, not effectiveness evidence.");
        default ->
            whatChanged.add(
                "Instruction "
                    + instruction.id()
                    + " ("
                    + instruction.actionType()
                    + ") succeeded with result "
                    + instruction.resultId()
                    + ".");
      }
    }
    for (RemediationReview plan : remediationReviews) {
      if (plan.closedByDecision()) {
        whatChanged.add(
            "Remediation plan '"
                + plan.title()
                + "' was closed by an explicit CLOSE_COMPLETED decision. Closure is a human"
                + " decision on the plan; it does not by itself establish that risk decreased.");
      }
      if (plan.riskAcceptedByDecision()) {
        whatChanged.add(
            "Risk on remediation plan '"
                + plan.title()
                + "' was accepted by an explicit ACCEPT_RISK decision. Risk acceptance is not"
                + " remediation and not effectiveness.");
      }
    }

    long succeededCount =
        instructions.stream()
            .filter(instruction -> "SUCCEEDED".equals(instruction.classification()))
            .count();
    String classification;
    String basis;
    if ("NOT_APPROVED".equals(decisionContext.eligibility())) {
      classification = "NOT_ASSESSED";
      basis =
          "The package has no approval decision and nothing was executed through it, so"
              + " effectiveness is not assessed.";
    } else if (succeededCount == 0) {
      classification = "NOT_ASSESSED";
      basis =
          "No instruction has succeeded yet. Proposed and authorized instructions, package"
              + " approval, and attached evidence are not effectiveness evidence, so effectiveness"
              + " is not assessed.";
    } else {
      classification = "INSUFFICIENT_EVIDENCE";
      basis =
          succeededCount
              + " instruction(s) succeeded and the operational states above are the actual"
              + " recorded states, but no source record documents a before condition and an"
              + " after condition with a reliable relationship to this decision. Completion,"
              + " closure, risk acceptance, monitoring review outcomes, evidence attachment,"
              + " approval, and instruction success are not effectiveness evidence, so"
              + " effectiveness cannot be established from the available records.";
    }

    List<String> unknown = new ArrayList<>();
    unknown.add(
        "Whether the underlying risk changed: no before/after measurement tied to this decision"
            + " exists in the source records.");
    unknown.add(
        "Whether any recorded change was caused by this decision: causal attribution is"
            + " NOT_ESTABLISHED.");
    unknown.add(
        "The state of anything outside Validexia: no external monitoring or verification is"
            + " enabled.");
    long unverifiable =
        outstanding.stream().filter(item -> "LINK_UNVERIFIABLE".equals(item.type())).count();
    if (unverifiable > 0) {
      unknown.add(
          unverifiable
              + " linked record(s) could not be verified in this tenant; their states are"
              + " unavailable.");
    }
    if (monitoringReviews.stream().anyMatch(record -> record.reviews().isEmpty())) {
      unknown.add(
          "At least one linked monitoring record has no recorded review yet, so no manual"
              + " observation exists for it.");
    }

    return new Effectiveness(
        classification,
        basis,
        List.of(),
        "NOT_ESTABLISHED",
        "No explicit causal evidence and independent causal decision exists in the source"
            + " records. A change recorded after a decision is not established as caused by it,"
            + " and no causal score or confidence is inferred.",
        whatChanged,
        unknown);
  }

  // -- Helpers ----------------------------------------------------------------------

  private static Map<String, String> safeMap(@Nullable JsonNode node, Set<String> safeKeys) {
    Map<String, String> values = new LinkedHashMap<>();
    if (node != null && node.isObject()) {
      node.properties()
          .forEach(
              entry -> {
                if (safeKeys.contains(entry.getKey()) && !entry.getValue().isNull()) {
                  values.put(entry.getKey(), entry.getValue().asText());
                }
              });
    }
    return values;
  }

  private static @Nullable String textOrNull(@Nullable JsonNode node) {
    return node == null || node.isNull() ? null : node.asText();
  }

  private static @Nullable UUID uuidOrNull(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
