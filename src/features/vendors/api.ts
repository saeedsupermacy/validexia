// src/features/vendors/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors VendorController (backend, /api/v1/vendors)
 * field for field. The API deliberately has NO riskScore/riskLevel: scores
 * belong to the assessments slice and the (still open) scoring decision, so
 * nothing here invents them.
 */

export type ApiCriticality = 'Tier 1' | 'Tier 2' | 'Tier 3';
export type ApiVendorStatus = 'Active' | 'Terminated';

export interface ApiVendor {
 id: string;
 name: string;
 legalName: string | null;
 lei: string | null;
 jurisdiction: string | null;
 code: string;
 category: string | null;
 domain: string | null;
 website: string | null;
 description: string | null;
 criticality: ApiCriticality;
 ownerUserId: string | null;
 status: ApiVendorStatus;
 /** ISO date (yyyy-mm-dd) or null. */
 contractStart: string | null;
 /** ISO date (yyyy-mm-dd) or null. */
 contractEnd: string | null;
 tieringComplete: boolean;
}

export interface ApiDependentSystem {
 id: string;
 name: string;
 dataHandled: string | null;
 residency: string | null;
}

export interface DependentSystemInput {
 name: string;
 dataHandled: string | null;
 residency: string | null;
}

/** POST /vendors body. criticality may be omitted (database defaults Tier 3);
 *  tieringComplete is a primitive boolean server-side and must be sent. */
export interface VendorCreatePayload {
 name: string;
 legalName: string | null;
 lei: string | null;
 jurisdiction: string | null;
 code: string;
 category: string | null;
 domain: string | null;
 website: string | null;
 description: string | null;
 criticality: ApiCriticality | null;
 ownerUserId: string | null;
 contractStart: string | null;
 contractEnd: string | null;
 tieringComplete: boolean;
}

/** PUT /vendors/{id} body: full replace, criticality required, code immutable
 *  (it is not part of the update contract at all). */
export interface VendorUpdatePayload {
 name: string;
 legalName: string | null;
 lei: string | null;
 jurisdiction: string | null;
 category: string | null;
 domain: string | null;
 website: string | null;
 description: string | null;
 criticality: ApiCriticality;
 ownerUserId: string | null;
 contractStart: string | null;
 contractEnd: string | null;
 tieringComplete: boolean;
}

export const vendorsApi = {
 list: (signal?: AbortSignal) => api.get<ApiVendor[]>('/vendors', { signal }),

 getById: (id: string, signal?: AbortSignal) => api.get<ApiVendor>(`/vendors/${id}`, { signal }),

 create: (payload: VendorCreatePayload) => api.post<ApiVendor>('/vendors', payload),

 update: (id: string, payload: VendorUpdatePayload) => api.put<ApiVendor>(`/vendors/${id}`, payload),

 terminate: (id: string) => api.post<ApiVendor>(`/vendors/${id}/terminate`),

 listDependentSystems: (id: string, signal?: AbortSignal) =>
 api.get<ApiDependentSystem[]>(`/vendors/${id}/dependent-systems`, { signal }),

 replaceDependentSystems: (id: string, systems: DependentSystemInput[]) =>
 api.put<ApiDependentSystem[]>(`/vendors/${id}/dependent-systems`, systems),
};

/** Inherent-risk inputs (M3.28–M3.30). Qualitative typed values only — no
 *  numeric mapping, weight, score, band or confidence exists server-side. */
export type RiskInputDimension = 'DATA_ACCESSED' | 'BUSINESS_IMPACT' | 'SUBSTITUTABILITY';

export interface ApiRiskInputDimension {
 dimension: RiskInputDimension;
 assessmentId: string | null;
 state: 'ASSESSED' | 'UNKNOWN' | 'NOT_ASSESSED';
 value: string | null;
 valueStatus: 'RECORDED' | 'UNKNOWN' | 'VALUE_NOT_RECORDED' | 'NOT_ASSESSED';
 rationale: string | null;
 sourceDescription: string | null;
 assessedByUserId: string | null;
 assessedAt: string | null;
 historyCount: number;
}

export interface ApiRiskInputs {
 vendorId: string;
 inputStatus: 'NOT_ASSESSED' | 'INCOMPLETE' | 'COMPLETE';
 dimensions: ApiRiskInputDimension[];
}

export interface RiskInputPayload {
 dimension: RiskInputDimension;
 assessmentState: 'ASSESSED' | 'UNKNOWN';
 value: string | null;
 rationale: string;
 sourceDescription: string | null;
}

export interface ApiEvidenceLink {
 id: string;
 evidenceRecordId: string;
 documentId: string;
 pageNumber: number | null;
 quoteText: string;
 linkedByUserId: string;
 linkedAt: string;
 state: 'ACTIVE' | 'UNLINKED';
 unlinkedByUserId: string | null;
 unlinkedAt: string | null;
}

/** Vendor control assurance (M3.32): 8 fixed domains, implementation and
 *  effectiveness separate, independent verifier, max 12-month validity. */
export type ControlDomain =
 | 'GOVERNANCE_SECURITY_MANAGEMENT' | 'IDENTITY_ACCESS_MANAGEMENT'
 | 'DATA_PROTECTION_PRIVACY' | 'VULNERABILITY_SECURITY_OPERATIONS'
 | 'INCIDENT_RESPONSE_BREACH_MANAGEMENT' | 'BUSINESS_CONTINUITY_DISASTER_RECOVERY'
 | 'SUBCONTRACTOR_FOURTH_PARTY_MANAGEMENT' | 'COMPLIANCE_INDEPENDENT_ASSURANCE';

export interface ApiControlLatest {
 assessmentId: string;
 implementationStatus: string;
 effectivenessStatus: string;
 validFrom: string;
 validUntil: string;
 assessedByUserId: string;
 assessedAt: string;
 verificationDecision: string | null;
 derivedState: string;
}

export interface ApiVendorControl {
 id: string;
 vendorId: string;
 domain: ControlDomain;
 controlName: string;
 controlDescription: string;
 createdByUserId: string;
 createdAt: string;
 assessmentCount: number;
 latestAssessment: ApiControlLatest | null;
}

export interface ApiControlAssessment {
 id: string;
 controlId: string;
 implementationStatus: string;
 implementationRationale: string;
 effectivenessStatus: string;
 effectivenessRationale: string;
 sourceDescription: string | null;
 validFrom: string;
 validUntil: string;
 assessedByUserId: string;
 assessedAt: string;
 supersedesAssessmentId: string | null;
 verificationDecision: string | null;
 verificationRationale: string | null;
 verifiedByUserId: string | null;
 verifiedAt: string | null;
 derivedState: string;
}

export interface ControlAssessmentPayload {
 implementationStatus: string;
 implementationRationale: string;
 effectivenessStatus: string;
 effectivenessRationale: string;
 sourceDescription: string | null;
 validFrom: string;
 validUntil: string;
 supersedesAssessmentId: string | null;
}

export const assuranceApi = {
 getRiskInputs: (vendorId: string, signal?: AbortSignal) =>
 api.get<ApiRiskInputs>(`/vendors/${vendorId}/risk-inputs`, { signal }),
 recordRiskInput: (vendorId: string, payload: RiskInputPayload) =>
 api.post<ApiRiskInputs>(`/vendors/${vendorId}/risk-inputs`, payload),
 listRiskInputEvidence: (vendorId: string, assessmentId: string, signal?: AbortSignal) =>
 api.get<ApiEvidenceLink[]>(`/vendors/${vendorId}/risk-inputs/${assessmentId}/evidence`, { signal }),
 linkRiskInputEvidence: (vendorId: string, assessmentId: string, evidenceRecordId: string) =>
 api.post<ApiEvidenceLink>(`/vendors/${vendorId}/risk-inputs/${assessmentId}/evidence`, { evidenceRecordId }),
 unlinkRiskInputEvidence: (vendorId: string, assessmentId: string, linkId: string) =>
 api.delete<ApiEvidenceLink>(`/vendors/${vendorId}/risk-inputs/${assessmentId}/evidence/${linkId}`),
 listControls: (vendorId: string, signal?: AbortSignal) =>
 api.get<ApiVendorControl[]>(`/vendors/${vendorId}/controls`, { signal }),
 registerControl: (vendorId: string, payload: { domain: ControlDomain; controlName: string; controlDescription: string }) =>
 api.post<ApiVendorControl>(`/vendors/${vendorId}/controls`, payload),
 listAssessments: (vendorId: string, controlId: string, signal?: AbortSignal) =>
 api.get<ApiControlAssessment[]>(`/vendors/${vendorId}/controls/${controlId}/assessments`, { signal }),
 recordAssessment: (vendorId: string, controlId: string, payload: ControlAssessmentPayload) =>
 api.post<ApiControlAssessment>(`/vendors/${vendorId}/controls/${controlId}/assessments`, payload),
 verifyAssessment: (vendorId: string, controlId: string, assessmentId: string, decision: 'VERIFIED' | 'REJECTED', rationale: string) =>
 api.post<ApiControlAssessment>(`/vendors/${vendorId}/controls/${controlId}/assessments/${assessmentId}/verification`, { decision, rationale }),
 listControlEvidence: (vendorId: string, controlId: string, assessmentId: string, signal?: AbortSignal) =>
 api.get<ApiEvidenceLink[]>(`/vendors/${vendorId}/controls/${controlId}/assessments/${assessmentId}/evidence`, { signal }),
 linkControlEvidence: (vendorId: string, controlId: string, assessmentId: string, evidenceRecordId: string) =>
 api.post<ApiEvidenceLink>(`/vendors/${vendorId}/controls/${controlId}/assessments/${assessmentId}/evidence`, { evidenceRecordId }),
 unlinkControlEvidence: (vendorId: string, controlId: string, assessmentId: string, linkId: string) =>
 api.delete<ApiEvidenceLink>(`/vendors/${vendorId}/controls/${controlId}/assessments/${assessmentId}/evidence/${linkId}`),
};
