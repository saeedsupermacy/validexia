// src/features/outcome-assessments/service.ts
import {
 outcomeAssessmentsApi,
 type ApiAssessmentDetail,
 type ApiAssessmentPage,
 type ApiDecisionPage,
 type CreateAssessmentBody,
 type DecisionType,
 type UpdateDraftBody,
} from './api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';

/**
 * Adapter seam between the outcome-assessment UI and the real backend
 * (M3.21). No demo data and no fallback: server records are validated
 * before rendering, mutations are reflected only after the server confirms
 * them, and the backend stays authoritative for eligibility, conclusion
 * minimums, independence, and stale-source refusal.
 */

export const ASSESSMENT_NOTICE =
 'Human outcome assessment: an assessor records what they observed, against which baseline and current sources, with which evidence and limitations, and proposes an effectiveness conclusion. An independent manager reviews the exact submitted version. Approval records a human conclusion only — it changes no execution, remediation, monitoring, finding, or risk record, and causal attribution is always NOT ESTABLISHED.';

export const STATUS_LABELS: Record<string, string> = {
 DRAFT: 'Draft',
 SUBMITTED: 'Submitted — awaiting independent review',
 CHANGES_REQUESTED: 'Changes requested',
 APPROVED: 'Approved',
 REJECTED: 'Rejected',
 WITHDRAWN: 'Withdrawn',
};

export const SCOPE_LABELS: Record<string, string> = {
 INSTRUCTION: 'One instruction',
 INSTRUCTION_GROUP: 'Instruction group',
 REMEDIATION_OUTCOME: 'Remediation outcome',
 MONITORING_OUTCOME: 'Monitoring outcome',
};

export const OBSERVED_LABELS: Record<string, string> = {
 POSITIVE_CHANGE_OBSERVED: 'Positive change observed',
 NO_CHANGE_OBSERVED: 'No change observed',
 NEGATIVE_CHANGE_OBSERVED: 'Negative change observed',
 OUTCOME_UNCLEAR: 'Outcome unclear',
 NOT_OBSERVED: 'Not observed',
};

export const CONCLUSION_LABELS: Record<string, string> = {
 EFFECTIVE: 'Effective',
 PARTIALLY_EFFECTIVE: 'Partially effective',
 NOT_EFFECTIVE: 'Not effective',
 INCONCLUSIVE: 'Inconclusive',
 NOT_ASSESSED: 'Not assessed',
};

export const DECISION_LABELS: Record<string, string> = {
 APPROVED: 'Approved',
 REJECTED: 'Rejected',
 CHANGES_REQUESTED: 'Changes requested',
};

export const LIMITATION_LABELS: Record<string, string> = {
 MISSING_BASELINE: 'Missing baseline',
 MISSING_CURRENT: 'Missing current source',
 INCOMPLETE_HISTORY: 'Incomplete history',
 UNVERIFIED_DOCUMENT: 'Unverified document',
 CONFLICTING_EVIDENCE: 'Conflicting evidence',
 EXTERNAL_FACTORS: 'External factors',
 INSUFFICIENT_TIME: 'Insufficient time elapsed',
 UNCLEAR_RELATIONSHIP: 'Unclear relationship to the decision',
 INSUFFICIENT_EVIDENCE: 'Insufficient evidence',
};

export const SOURCE_TYPE_LABELS: Record<string, string> = {
 DOCUMENT: 'Document',
 REMEDIATION_PLAN: 'Remediation plan',
 MONITORING_RECORD: 'Monitoring record',
 INSTRUCTION: 'Instruction',
 RISK_EVENT: 'Risk event',
 MANUAL_OBSERVATION: 'Manual observation (user-reported)',
 NONE: 'None — unavailable',
};

const STATUSES = Object.keys(STATUS_LABELS);
const CONCLUSIONS = Object.keys(CONCLUSION_LABELS);

function asRecord(raw: unknown, what: string): Record<string, unknown> {
 if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) {
 throw new Error(`${what} is not an object`);
 }
 return raw as Record<string, unknown>;
}

function validateAssessment(raw: unknown): void {
 const assessment = asRecord(raw, 'outcome assessment');
 if (!STATUSES.includes(String(assessment.status))) {
 throw new Error(`unknown assessment status ${String(assessment.status)}`);
 }
 if (assessment.causalAttribution !== 'NOT_ESTABLISHED') {
 throw new Error(`causal attribution must be NOT_ESTABLISHED, got ${String(assessment.causalAttribution)}`);
 }
 if (assessment.conclusion !== null && assessment.conclusion !== undefined
 && !CONCLUSIONS.includes(String(assessment.conclusion))) {
 throw new Error(`unknown conclusion ${String(assessment.conclusion)}`);
 }
}

export function parseDetail(raw: unknown): ApiAssessmentDetail {
 const detail = asRecord(raw, 'outcome assessment detail');
 for (const section of ['assessment', 'versions', 'decisions', 'evidence']) {
 if (!(section in detail)) throw new Error(`outcome assessment detail is missing ${section}`);
 }
 validateAssessment(detail.assessment);
 return raw as ApiAssessmentDetail;
}

export function parsePage(raw: unknown): ApiAssessmentPage {
 const page = asRecord(raw, 'outcome assessment page');
 if (!Array.isArray(page.items)) throw new Error('outcome assessment page items is not a list');
 page.items.forEach(validateAssessment);
 return raw as ApiAssessmentPage;
}

export async function loadAssessments(
 query: { packageId?: string; status?: string; limit?: number } = {},
 signal?: AbortSignal,
): Promise<{ page: ApiAssessmentPage; tenant: TenantContext }> {
 const tenant = await ensureTenantContext(signal);
 return { page: parsePage(await outcomeAssessmentsApi.list(query, signal)), tenant };
}

export async function loadDetail(id: string, signal?: AbortSignal): Promise<ApiAssessmentDetail> {
 await ensureTenantContext(signal);
 return parseDetail(await outcomeAssessmentsApi.detail(id, signal));
}

export async function loadDecisionHistory(
 signal?: AbortSignal,
): Promise<{ page: ApiDecisionPage; tenant: TenantContext }> {
 const tenant = await ensureTenantContext(signal);
 const raw = await outcomeAssessmentsApi.decisionHistory(50, 0, signal);
 const page = asRecord(raw, 'decision history');
 if (!Array.isArray(page.items)) throw new Error('decision history items is not a list');
 return { page: raw, tenant };
}

export async function createAssessment(body: CreateAssessmentBody): Promise<ApiAssessmentDetail> {
 await ensureTenantContext();
 return parseDetail(await outcomeAssessmentsApi.create(body));
}

export async function updateDraft(id: string, body: UpdateDraftBody): Promise<ApiAssessmentDetail> {
 await ensureTenantContext();
 return parseDetail(await outcomeAssessmentsApi.updateDraft(id, body));
}

export async function submitAssessment(id: string, expectedVersion: number): Promise<ApiAssessmentDetail> {
 await ensureTenantContext();
 return parseDetail(await outcomeAssessmentsApi.submit(id, expectedVersion));
}

export async function reviseAssessment(id: string, expectedVersion: number): Promise<ApiAssessmentDetail> {
 await ensureTenantContext();
 return parseDetail(await outcomeAssessmentsApi.revise(id, expectedVersion));
}

export async function withdrawAssessment(id: string, expectedVersion: number): Promise<ApiAssessmentDetail> {
 await ensureTenantContext();
 return parseDetail(await outcomeAssessmentsApi.withdraw(id, expectedVersion));
}

export async function decideAssessment(
 id: string,
 submissionVersion: number,
 decisionType: DecisionType,
 reason: string | null,
): Promise<ApiAssessmentDetail> {
 await ensureTenantContext();
 return parseDetail(await outcomeAssessmentsApi.decide(id, submissionVersion, decisionType, reason));
}

export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}
