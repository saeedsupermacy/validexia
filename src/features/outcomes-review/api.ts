// src/features/outcomes-review/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors the execution outcomes and effectiveness
 * review endpoints (backend, /api/v1/outcome-reviews) field for field
 * (M3.20). Read-only: there is no execute, authorize, change, close, accept,
 * decide, upload, or unlink operation in this contract. Execution outcome,
 * operational outcome, effectiveness evidence, and causal attribution are
 * separate fields and are never interchanged; there are no scores,
 * percentages, probabilities, ROI figures, or confidence values anywhere.
 */

export type ExecutionClassification =
 | 'SUCCEEDED' | 'FAILED' | 'BLOCKED' | 'CANCELLED'
 | 'AUTHORIZED_NOT_EXECUTED' | 'EXECUTING' | 'UNKNOWN';

export type EffectivenessClassification =
 | 'DOCUMENTED_POSITIVE_CHANGE' | 'NO_CHANGE' | 'NEGATIVE_CHANGE'
 | 'INSUFFICIENT_EVIDENCE' | 'NOT_ASSESSED';

export interface ApiReviewCapability {
 area: string;
 source: string;
 status: string;
 establishable: string;
 limitations: string;
}

export interface ApiComparisonScenario {
 scenarioId: string | null;
 scenarioType: string | null;
 targetId: string | null;
 targetName: string | null;
 status: string | null;
}

export interface ApiSubmissionRef {
 id: string;
 submissionVersion: number;
 title: string;
 proposedDisposition: string;
 summary: string;
 rationale: string;
 evidenceFileNames: string[];
 submittedByUserId: string;
 submittedAt: string;
 approvedVersion: boolean;
}

export interface ApiDecisionContext {
 packageId: string;
 title: string;
 description: string | null;
 packageStatus: string;
 eligibility: string;
 proposedDisposition: string | null;
 ownerUserId: string;
 reviewerUserId: string | null;
 comparison: {
 comparisonId: string | null;
 generatedAt: string;
 historical: boolean;
 scenarios: ApiComparisonScenario[];
 };
 approvedSubmissionVersion: number | null;
 approvalDecisionId: string | null;
 approvedByUserId: string | null;
 approvedAt: string | null;
 approvalReason: string | null;
 approvedVersion: ApiSubmissionRef | null;
 versions: ApiSubmissionRef[];
 decisions: {
 id: string;
 decisionType: string;
 reason: string;
 decidedByUserId: string;
 decidedAt: string;
 submissionVersion: number;
 }[];
 packageCreatedAt: string;
 packageUpdatedAt: string;
}

export interface ApiPlanSummary {
 id: string;
 status: string;
 approvedSubmissionVersion: number;
 approvalDecisionId: string;
 createdByUserId: string;
 cancelledByUserId: string | null;
 cancelledAt: string | null;
 cancelReason: string | null;
 instructionTotal: number;
 instructionProposed: number;
 instructionAuthorized: number;
 instructionSucceeded: number;
 instructionFailed: number;
 instructionBlocked: number;
 instructionCancelled: number;
 createdAt: string;
 updatedAt: string;
}

export interface ApiExecutionSummary {
 planCount: number;
 plansIncomplete: boolean;
 plans: ApiPlanSummary[];
 instructionTotal: number;
 succeeded: number;
 failed: number;
 blocked: number;
 cancelled: number;
 authorizedNotExecuted: number;
 executing: number;
 unknown: number;
 instructionsIncomplete: boolean;
}

export interface ApiHistoryRef {
 id: string;
 planId: string;
 instructionId: string | null;
 eventType: string;
 actorUserId: string;
 details: Record<string, string>;
 createdAt: string;
}

export interface ApiInstructionReview {
 id: string;
 planId: string;
 actionType: string;
 targetType: string;
 targetId: string;
 parameterSummary: Record<string, string>;
 redactedParameterKeys: string[];
 actualStatus: string;
 classification: ExecutionClassification;
 classificationNote: string;
 createdByUserId: string;
 createdAt: string;
 authorizedByUserId: string | null;
 authorizedAt: string | null;
 executedByUserId: string | null;
 executedAt: string | null;
 attemptCount: number;
 failureCode: string | null;
 failureDescription: string | null;
 resultType: string | null;
 resultId: string | null;
 resultSummary: Record<string, string>;
 resultVerifiable: boolean;
 cancelledByUserId: string | null;
 cancelledAt: string | null;
 cancelReason: string | null;
 history: ApiHistoryRef[];
}

export interface ApiRemediationReview {
 planId: string;
 linkage: string;
 linkedInstructionIds: string[];
 findingId: string;
 findingTitle: string;
 findingStatus: string;
 severity: string;
 assessmentId: string;
 vendorId: string;
 title: string;
 description: string | null;
 status: string;
 ownerUserId: string;
 dueDate: string | null;
 overdue: boolean;
 createdByUserId: string;
 createdAt: string;
 updatedAt: string;
 cycle: number;
 planCreatedByInstruction: boolean;
 actionTotal: number;
 actionCompleted: number;
 actionBlocked: number;
 actions: {
 id: string;
 title: string;
 description: string | null;
 status: string;
 ownerUserId: string | null;
 dueDate: string | null;
 overdue: boolean;
 createdByUserId: string;
 createdAt: string;
 updatedAt: string;
 createdByInstruction: boolean;
 }[];
 decisions: {
 id: string;
 decisionType: string;
 reason: string;
 decidedByUserId: string;
 decidedAt: string;
 submissionVersion: number;
 previousDecisionId: string | null;
 }[];
 closedByDecision: boolean;
 riskAcceptedByDecision: boolean;
 evidenceCount: number;
}

export interface ApiRiskEventReview {
 id: string;
 linkage: string;
 title: string;
 description: string | null;
 eventType: string;
 severity: string;
 status: string;
 unresolved: boolean;
 sourceType: string;
 sourceAction: string | null;
 targetType: string;
 targetId: string;
 targetLabel: string | null;
 monitoringId: string | null;
 findingId: string | null;
 remediationPlanId: string | null;
 ownerUserId: string | null;
 reporterUserId: string | null;
 detectedAt: string;
 observedAt: string | null;
 evidenceCount: number;
 decisions: {
 id: string;
 decisionType: string;
 reason: string;
 decidedByUserId: string;
 decidedAt: string;
 submissionVersion: number;
 previousStatus: string;
 previousDecisionId: string | null;
 }[];
 createdAt: string;
 updatedAt: string;
}

export interface ApiMonitoringReview {
 recordId: string;
 linkage: string;
 linkedInstructionIds: string[];
 targetType: string;
 targetId: string;
 targetLabel: string | null;
 ownerUserId: string;
 status: string;
 cadence: string;
 lastReviewedAt: string | null;
 nextReviewAt: string;
 overdue: boolean;
 monitoringKind: string;
 createdByUserId: string;
 createdAt: string;
 updatedAt: string;
 reviews: {
 id: string;
 outcome: string;
 notes: string | null;
 reviewedByUserId: string;
 reviewedAt: string;
 recordedByInstruction: boolean;
 }[];
 linkedEvents: ApiRiskEventReview[];
 evidenceCount: number;
}

export interface ApiEvidenceRef {
 targetType: string;
 targetId: string;
 linkId: string | null;
 documentId: string;
 fileName: string;
 fileType: string;
 fileSize: number;
 sha256: string | null;
 processingStatus: string;
 available: boolean;
 linkedByUserId: string | null;
 linkedAt: string | null;
 unlinkedAt: string | null;
 active: boolean;
}

export interface ApiOutstandingItem {
 type: string;
 sourceType: string;
 sourceId: string;
 planId: string | null;
 instructionId: string | null;
 description: string;
 since: string | null;
}

export interface ApiEffectiveness {
 classification: EffectivenessClassification;
 basis: string;
 documentedChangeEvidence: string[];
 causalAttribution: string;
 causalBasis: string;
 whatChanged: string[];
 unknown: string[];
}

export interface ApiCoverage {
 sections: {
 section: string;
 returned: number;
 total: number | null;
 incomplete: boolean;
 note: string;
 }[];
 unavailable: string[];
 complete: boolean;
}

export interface ApiAssessmentSummary {
 id: string;
 executionPlanId: string;
 approvedSubmissionVersion: number;
 scopeType: string;
 status: string;
 submissionVersion: number;
 assessorUserId: string;
 submittedByUserId: string | null;
 submittedAt: string | null;
 observedClassification: string | null;
 proposedConclusion: string | null;
 approvedConclusion: string | null;
 reviewerUserId: string | null;
 reviewedAt: string | null;
 decisionType: string | null;
 evidenceCount: number;
 parentAssessmentId: string | null;
 parentSubmissionVersion: number | null;
 followUpTrigger: string | null;
 followUpReason: string | null;
 evidenceAddedCount: number | null;
 limitations: string[];
 limitationNote: string | null;
 causalAttribution: string;
 createdAt: string;
 updatedAt: string;
}

export interface ApiAssessmentLineage {
 latestSubmittedAssessmentId: string | null;
 latestApprovedAssessmentId: string | null;
 previousApprovedAssessmentId: string | null;
 pendingAssessmentIds: string[];
 rejectedOrWithdrawnAssessmentIds: string[];
 note: string;
}

export interface ApiOutcomeReview {
 decisionContext: ApiDecisionContext;
 executionSummary: ApiExecutionSummary;
 instructions: ApiInstructionReview[];
 remediation: ApiRemediationReview[];
 monitoring: ApiMonitoringReview[];
 riskEvents: ApiRiskEventReview[];
 evidence: ApiEvidenceRef[];
 outstanding: ApiOutstandingItem[];
 effectiveness: ApiEffectiveness;
 assessments: ApiAssessmentSummary[];
 assessmentLineage: ApiAssessmentLineage;
 coverage: ApiCoverage;
 limitations: string[];
 generatedAt: string;
}

export const outcomesReviewApi = {
 capabilities: (signal?: AbortSignal) =>
 api.get<ApiReviewCapability[]>('/outcome-reviews/capabilities', { signal }),

 review: (packageId: string, signal?: AbortSignal) =>
 api.get<ApiOutcomeReview>(`/outcome-reviews/packages/${packageId}`, { signal }),
};
