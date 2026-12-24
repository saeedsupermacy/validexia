// src/features/outcome-assessments/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors the outcome evidence capture and
 * independent effectiveness review and follow-up reassessment endpoints (backend,
 * /api/v1/outcome-assessments) field for field (M3.21). A human assessor
 * records a structured observation and proposes an effectiveness
 * conclusion; an independent manager reviews the exact submitted version.
 * Causal attribution is always NOT_ESTABLISHED; there are no scores,
 * percentages, or probabilities anywhere. Evidence documents are existing
 * M3.12 documents linked through the documents endpoints — no upload here.
 */

export type AssessmentStatus =
 | 'DRAFT' | 'SUBMITTED' | 'CHANGES_REQUESTED' | 'APPROVED' | 'REJECTED' | 'WITHDRAWN';

export type ScopeType =
 | 'INSTRUCTION' | 'INSTRUCTION_GROUP' | 'REMEDIATION_OUTCOME' | 'MONITORING_OUTCOME';

export type ObservedClassification =
 | 'POSITIVE_CHANGE_OBSERVED' | 'NO_CHANGE_OBSERVED' | 'NEGATIVE_CHANGE_OBSERVED'
 | 'OUTCOME_UNCLEAR' | 'NOT_OBSERVED';

export type Conclusion =
 | 'EFFECTIVE' | 'PARTIALLY_EFFECTIVE' | 'NOT_EFFECTIVE' | 'INCONCLUSIVE' | 'NOT_ASSESSED';

export type DecisionType = 'APPROVED' | 'REJECTED' | 'CHANGES_REQUESTED';

export type FollowUpTrigger =
 | 'NEW_EVIDENCE' | 'CHANGED_OPERATIONAL_CONDITION' | 'NEW_MONITORING_OBSERVATION'
 | 'REMEDIATION_STATUS_CHANGE' | 'PREVIOUSLY_UNAVAILABLE_SOURCE' | 'CONTRADICTORY_EVIDENCE'
 | 'CORRECTION_TO_PRIOR_ASSESSMENT' | 'OTHER_DOCUMENTED_REASON';

export interface ApiFollowUpSourceRef {
 type: 'DOCUMENT' | 'REMEDIATION_PLAN' | 'MONITORING_RECORD' | 'INSTRUCTION' | 'RISK_EVENT'
 | 'MANUAL_OBSERVATION';
 id: string | null;
 label: string | null;
}

export interface ApiComparison {
 newInformation: string | null;
 changed: string | null;
 unchanged: string | null;
 unknown: string | null;
 justification: string | null;
}

export interface ApiScopeRef {
 type: 'INSTRUCTION' | 'REMEDIATION_PLAN' | 'MONITORING_RECORD';
 id: string;
}

export interface ApiSourceState {
 available: boolean;
 description: string | null;
 sourceType: string | null;
 sourceId: string | null;
 sourceLabel: string | null;
 observedDate: string | null;
}

export interface ApiEvidenceNote {
 documentId: string;
 source: string;
 why: string;
}

export interface ApiAssessmentContent {
 observedClassification?: ObservedClassification | null;
 observedExplanation?: string | null;
 baseline?: ApiSourceState | null;
 current?: ApiSourceState | null;
 comparisonSupported?: boolean | null;
 evidenceNotes?: ApiEvidenceNote[] | null;
 limitations?: string[] | null;
 limitationNote?: string | null;
 conclusion?: Conclusion | null;
 conclusionExplanation?: string | null;
 remainingGap?: string | null;
 comparison?: ApiComparison | null;
}

export interface ApiAssessment {
 id: string;
 tenantId: string;
 packageId: string;
 packageTitle: string;
 packageStatus: string;
 approvedSubmissionVersion: number;
 approvalDecisionId: string;
 executionPlanId: string;
 scopeType: ScopeType;
 scopeRefs: ApiScopeRef[];
 status: AssessmentStatus;
 assessorUserId: string;
 supersedesAssessmentId: string | null;
 parentAssessmentId: string | null;
 parentSubmissionVersion: number | null;
 parentStatus: AssessmentStatus | null;
 followUpTrigger: FollowUpTrigger | null;
 followUpReason: string | null;
 followUpSourceRefs: ApiFollowUpSourceRef[];
 followUpCount: number;
 content: ApiAssessmentContent;
 observedClassification: ObservedClassification | null;
 conclusion: Conclusion | null;
 causalAttribution: string;
 submissionVersion: number;
 submittedByUserId: string | null;
 submittedAt: string | null;
 withdrawnByUserId: string | null;
 withdrawnAt: string | null;
 evidenceCount: number;
 evidenceDocumentIds: string[];
 latestDecisionType: DecisionType | null;
 latestDecidedByUserId: string | null;
 latestDecidedAt: string | null;
 latestDecisionReason: string | null;
 version: number;
 createdAt: string;
 updatedAt: string;
}

export interface ApiAssessmentVersion {
 id: string;
 assessmentId: string;
 submissionVersion: number;
 scopeType: ScopeType;
 scopeRefs: ApiScopeRef[];
 content: ApiAssessmentContent;
 observedClassification: ObservedClassification;
 conclusion: Conclusion;
 causalAttribution: string;
 evidenceRefs: {
 linkId: string;
 documentId: string;
 fileName: string;
 sha256: string | null;
 source: string | null;
 why: string | null;
 }[];
 submittedByUserId: string;
 submittedAt: string;
}

export interface ApiAssessmentDecision {
 id: string;
 assessmentId: string;
 submissionVersion: number;
 decisionType: DecisionType;
 reason: string | null;
 decidedByUserId: string;
 decidedAt: string;
}

export interface ApiAssessmentEvidence {
 linkId: string;
 documentId: string;
 fileName: string;
 fileType: string;
 fileSize: number;
 sha256: string | null;
 processingStatus: string;
 available: boolean;
 linkedByUserId: string;
 linkedAt: string;
}

export interface ApiParentContext {
 parent: ApiAssessment;
 pinnedVersion: ApiAssessmentVersion | null;
 pinnedDecision: ApiAssessmentDecision | null;
}

export interface ApiEvidenceComparison {
 parentEvidenceDocumentIds: string[];
 currentEvidenceDocumentIds: string[];
 retainedDocumentIds: string[];
 addedDocumentIds: string[];
 notRetainedDocumentIds: string[];
}

export interface ApiAssessmentDetail {
 assessment: ApiAssessment;
 versions: ApiAssessmentVersion[];
 decisions: ApiAssessmentDecision[];
 evidence: ApiAssessmentEvidence[];
 parent: ApiParentContext | null;
 evidenceComparison: ApiEvidenceComparison | null;
}

export interface ApiFollowUpEligibility {
 eligible: boolean;
 reasons: string[];
 parentStatus: AssessmentStatus | null;
 parentSubmissionVersion: number | null;
 latestDecisionType: DecisionType | null;
}

export interface ApiLineagePage {
 items: ApiAssessment[];
 total: number;
 limit: number;
 offset: number;
 latestSubmittedAssessmentId: string | null;
 latestApprovedAssessmentId: string | null;
 previousApprovedAssessmentId: string | null;
 pendingAssessmentIds: string[];
}

export interface CreateFollowUpBody {
 followUpTrigger: FollowUpTrigger;
 followUpReason: string;
 followUpSourceRefs: ApiFollowUpSourceRef[];
 content: ApiAssessmentContent;
}

export interface ApiAssessmentPage {
 items: ApiAssessment[];
 total: number;
 limit: number;
 offset: number;
}

export interface ApiDecisionPage {
 items: ApiAssessmentDecision[];
 total: number;
 limit: number;
 offset: number;
}

export interface CreateAssessmentBody {
 packageId: string;
 executionPlanId: string;
 scopeType: ScopeType;
 scopeRefs: ApiScopeRef[];
 content: ApiAssessmentContent;
 supersedesAssessmentId?: string | null;
}

export interface UpdateDraftBody {
 expectedVersion: number;
 scopeType: ScopeType;
 scopeRefs: ApiScopeRef[];
 content: ApiAssessmentContent;
}

export const outcomeAssessmentsApi = {
 list: (query: { packageId?: string; executionPlanId?: string; status?: string; limit?: number; offset?: number } = {}, signal?: AbortSignal) => {
 const params: Record<string, string> = {};
 if (query.packageId) params.packageId = query.packageId;
 if (query.executionPlanId) params.executionPlanId = query.executionPlanId;
 if (query.status) params.status = query.status;
 params.limit = String(query.limit ?? 50);
 params.offset = String(query.offset ?? 0);
 return api.get<ApiAssessmentPage>('/outcome-assessments', { params, signal });
 },

 decisionHistory: (limit = 50, offset = 0, signal?: AbortSignal) =>
 api.get<ApiDecisionPage>('/outcome-assessments/decisions', {
 params: { limit: String(limit), offset: String(offset) }, signal,
 }),

 create: (body: CreateAssessmentBody) =>
 api.post<ApiAssessmentDetail>('/outcome-assessments', body),

 detail: (id: string, signal?: AbortSignal) =>
 api.get<ApiAssessmentDetail>(`/outcome-assessments/${id}`, { signal }),

 updateDraft: (id: string, body: UpdateDraftBody) =>
 api.patch<ApiAssessmentDetail>(`/outcome-assessments/${id}`, body),

 submit: (id: string, expectedVersion: number) =>
 api.post<ApiAssessmentDetail>(`/outcome-assessments/${id}/submit`, { expectedVersion }),

 revise: (id: string, expectedVersion: number) =>
 api.post<ApiAssessmentDetail>(`/outcome-assessments/${id}/revise`, { expectedVersion }),

 withdraw: (id: string, expectedVersion: number) =>
 api.post<ApiAssessmentDetail>(`/outcome-assessments/${id}/withdraw`, { expectedVersion }),

 decide: (id: string, submissionVersion: number, decisionType: DecisionType, reason: string | null) =>
 api.post<ApiAssessmentDetail>(`/outcome-assessments/${id}/decisions`, {
 submissionVersion, decisionType, reason,
 }),

 followUpEligibility: (id: string, signal?: AbortSignal) =>
 api.get<ApiFollowUpEligibility>(`/outcome-assessments/${id}/follow-up-eligibility`, { signal }),

 createFollowUp: (id: string, body: CreateFollowUpBody) =>
 api.post<ApiAssessmentDetail>(`/outcome-assessments/${id}/follow-ups`, body),

 lineage: (id: string, limit = 100, offset = 0, signal?: AbortSignal) =>
 api.get<ApiLineagePage>(`/outcome-assessments/${id}/lineage`, {
 params: { limit: String(limit), offset: String(offset) }, signal,
 }),
};
