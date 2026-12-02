// src/features/assessments/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors AssessmentController (backend,
 * /api/v1/assessments) and AssessmentData field for field (M3.1).
 *
 * Contract rules the shapes below encode:
 * - Enum values travel as their display text ("In Review",
 *   "Pending Approval", …), exactly as the backend serializes them.
 * - A caller NEVER supplies a severity, a finding status, an evidence
 *   record id, page text, or a hash. Severity is computed server-side
 *   from the finding type by deterministic code; findings are born
 *   "Pending Approval"; evidence is a document REFERENCE (plus, for a
 *   finding, a proposed quotation the server verifies against the
 *   stored page text before anything is stored).
 * - The model-driven endpoints (extract, compare) fail closed on the
 *   server when no provider is configured — an error, never a
 *   fabricated answer. Their results carry the provider and model
 *   that produced them.
 */

export type ApiAssessmentStatus = 'Draft' | 'In Review' | 'Approved' | 'Rejected';
export type ApiFindingType = 'Supported' | 'Unsupported' | 'Contradictory' | 'Missing';
export type ApiSeverity = 'Critical' | 'High' | 'Medium' | 'Low';
export type ApiFindingStatus = 'Draft' | 'Pending Approval' | 'Approved' | 'Rejected';

/** The only two values the decision endpoint accepts as a decision —
 *  the service rejects anything else ("decision must be Approved or
 *  Rejected"). A decision is a human action; there is no auto-decide. */
export type ApiFindingDecision = 'Approved' | 'Rejected';

export const ASSESSMENT_STATUSES: ApiAssessmentStatus[] = ['Draft', 'In Review', 'Approved', 'Rejected'];
export const FINDING_TYPES: ApiFindingType[] = ['Supported', 'Unsupported', 'Contradictory', 'Missing'];
export const SEVERITIES: ApiSeverity[] = ['Critical', 'High', 'Medium', 'Low'];
export const FINDING_STATUSES: ApiFindingStatus[] = ['Draft', 'Pending Approval', 'Approved', 'Rejected'];

export interface ApiAssessment {
 id: string;
 tenantId: string;
 vendorId: string;
 status: ApiAssessmentStatus;
 createdByUserId: string;
 /** ISO instant. */
 createdAt: string;
 /** ISO instant. */
 updatedAt: string;
}

export interface ApiClaim {
 id: string;
 assessmentId: string;
 questionText: string;
 answerText: string;
 /** ISO instant. */
 createdAt: string;
}

/** A questionnaire answer as supplied by a caller, before any model
 *  sees it (POST claims / extract body member). */
export interface ApiClaimInput {
 questionText: string;
 answerText: string;
}

/** A reference to one page of one of the tenant's documents (POST
 *  compare body member). Deliberately carries neither text nor a
 *  hash — the server resolves the stored page itself. */
export interface ApiEvidencePassage {
 documentId: string;
 pageNumber: number;
}

/** A proposed quotation of one referenced page (finding evidence).
 *  The server verifies the quote against the stored page text; an
 *  unverifiable quotation is a client error and nothing is stored. */
export interface ApiCitation {
 documentId: string;
 pageNumber: number;
 quote: string;
}

export interface ApiFinding {
 id: string;
 tenantId: string;
 assessmentId: string;
 claimId: string | null;
 findingType: ApiFindingType;
 /** Server-computed from the finding type; never caller-supplied. */
 severity: ApiSeverity;
 title: string;
 explanation: string;
 evidenceRecordId: string | null;
 evidencePageNumber: number | null;
 evidenceQuote: string | null;
 evidenceQuoteSha256: string | null;
 status: ApiFindingStatus;
 decidedByUserId: string | null;
 /** ISO instant or null. */
 decidedAt: string | null;
 decisionReason: string | null;
 /** ISO instant. */
 createdAt: string;
 /** ISO instant. */
 updatedAt: string;
}

/** POST /assessments/{id}/extract result. */
export interface ApiExtractClaimsResult {
 assessmentId: string;
 claimCount: number;
 claims: ApiClaim[];
 provider: string;
 model: string;
}

/** POST /assessments/{id}/compare result. */
export interface ApiCompareClaimsResult {
 assessmentId: string;
 findingCount: number;
 findings: ApiFinding[];
 provider: string;
 model: string;
}

/** POST /assessments/{id}/findings result. The finding is born
 *  "Pending Approval"; severity is the server's deterministic rule. */
export interface ApiCreateFindingResult {
 findingId: string;
 status: ApiFindingStatus;
 findingType: ApiFindingType;
 severity: ApiSeverity;
}

/** POST /assessments body. The vendor is the only input — status,
 *  creator, and timestamps are set by the server. */
export interface CreateAssessmentPayload {
 vendorId: string;
}

/** POST /assessments/{id}/findings body. No id, severity, status, or
 *  evidence record id exists — those are code-owned server-side. */
export interface CreateFindingPayload {
 claimId?: string | null;
 findingType: ApiFindingType;
 title: string;
 explanation: string;
 evidence?: ApiCitation | null;
}

/** POST /assessments/{id}/findings/{findingId}/decision body. */
export interface FindingDecisionPayload {
 decision: ApiFindingDecision;
 reason?: string | null;
}

export const assessmentsApi = {
 /** POST /assessments — create a Draft assessment for a vendor. */
 create: (payload: CreateAssessmentPayload) =>
 api.post<ApiAssessment>('/assessments', payload),

 /** GET /assessments — the tenant's assessments, optionally filtered
  *  to one vendor (server-side filter). */
 list: (vendorId?: string, signal?: AbortSignal) => {
 const params: Record<string, string> = {};
 if (vendorId) params.vendorId = vendorId;
 return api.get<ApiAssessment[]>('/assessments', { params, signal });
 },

 /** GET /assessments/{id}. */
 getById: (id: string, signal?: AbortSignal) =>
 api.get<ApiAssessment>(`/assessments/${id}`, { signal }),

 /** POST /assessments/{id}/status — lifecycle move; the legal
  *  transitions are enforced server-side (Approved/Rejected are
  *  terminal). Resolves with the updated assessment. */
 setStatus: (id: string, status: ApiAssessmentStatus) =>
 api.post<ApiAssessment>(`/assessments/${id}/status`, { status }),

 /** GET /assessments/{id}/claims. */
 listClaims: (id: string, signal?: AbortSignal) =>
 api.get<ApiClaim[]>(`/assessments/${id}/claims`, { signal }),

 /** POST /assessments/{id}/claims — REPLACES the whole claim set by
  *  hand (no model involved). Resolves with the new claim set. */
 replaceClaims: (id: string, claims: ApiClaimInput[]) =>
 api.post<ApiClaim[]>(`/assessments/${id}/claims`, { claims }),

 /** POST /assessments/{id}/extract — model-driven claim extraction
  *  from the supplied questionnaire answers; the result REPLACES the
  *  claim set. Fails closed server-side when no model provider is
  *  configured. */
 extractClaims: (id: string, claims: ApiClaimInput[]) =>
 api.post<ApiExtractClaimsResult>(`/assessments/${id}/extract`, { claims }),

 /** POST /assessments/{id}/compare — model-driven comparison of the
  *  assessment's claims against the supplied document passages
  *  (references only). Every citation is re-verified server-side
  *  before a finding is stored. Fails closed when unconfigured. */
 compareClaims: (id: string, passages: ApiEvidencePassage[]) =>
 api.post<ApiCompareClaimsResult>(`/assessments/${id}/compare`, { passages }),

 /** GET /assessments/{id}/findings. */
 listFindings: (id: string, signal?: AbortSignal) =>
 api.get<ApiFinding[]>(`/assessments/${id}/findings`, { signal }),

 /** POST /assessments/{id}/findings — create a finding as Pending
  *  Approval. A proposed citation that cannot be verified against
  *  the stored page text is a client error; nothing is stored. */
 createFinding: (id: string, payload: CreateFindingPayload) =>
 api.post<ApiCreateFindingResult>(`/assessments/${id}/findings`, payload),

 /** POST /assessments/{id}/findings/{findingId}/decision — the only
  *  path to Approved or Rejected; records the decider and reason.
  *  Resolves with the updated finding. */
 decideFinding: (id: string, findingId: string, payload: FindingDecisionPayload) =>
 api.post<ApiFinding>(`/assessments/${id}/findings/${findingId}/decision`, payload),
};
