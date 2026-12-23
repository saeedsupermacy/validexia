// src/features/fourth-parties/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors FourthPartyController (backend,
 * /api/v1/fourth-parties) field for field (M3.7).
 *
 * Three separate claims: a fourth-party organization exists, a vendor has
 * a relationship with it, and that relationship is relevant to a
 * particular arrangement. Every relationship/association is born
 * UNVERIFIED and confirmed only by an owner/admin other than the
 * proposer, with a mandatory verification note. Legacy dependent-system
 * names are untouched; promotion is an explicit human action.
 */

export type ApiPartyType =
 | 'SUBPROCESSOR'
 | 'DATA_PROCESSOR'
 | 'CLOUD_INFRASTRUCTURE_PROVIDER'
 | 'SAAS_TECHNOLOGY_PROVIDER'
 | 'PROFESSIONAL_SERVICES_PROVIDER'
 | 'OTHER';

export type ApiRelationshipType =
 | 'SUBCONTRACTOR'
 | 'SUBPROCESSOR'
 | 'SERVICE_PROVIDER'
 | 'TECHNOLOGY_PROVIDER'
 | 'INFRASTRUCTURE_PROVIDER'
 | 'OTHER';

export type ApiClaimStatus = 'UNVERIFIED' | 'CONFIRMED' | 'REVOKED' | 'ENDED';
export type ApiSourceKind = 'CUSTOMER_ENTERED' | 'VENDOR_PROVIDED';

export interface ApiFourthParty {
 id: string;
 name: string;
 partyType: ApiPartyType;
 description: string | null;
 status: ApiClaimStatus;
 createdByUserId: string;
 verifiedByUserId: string | null;
 verifiedAt: string | null;
 verificationNote: string | null;
 endedByUserId: string | null;
 endedAt: string | null;
 endReason: string | null;
 createdAt: string;
 updatedAt: string;
}

export interface ApiVendorFourthParty {
 id: string;
 vendorId: string;
 vendorName: string;
 fourthPartyId: string;
 fourthPartyName: string;
 relationshipType: ApiRelationshipType;
 relationshipExplanation: string | null;
 dataHandled: string | null;
 residency: string | null;
 status: ApiClaimStatus;
 fourthPartyStatus: ApiClaimStatus;
 sourceKind: string;
 sourceReference: string | null;
 sourceDependentSystemId: string | null;
 createdByUserId: string;
 verifiedByUserId: string | null;
 verifiedAt: string | null;
 verificationNote: string | null;
 endedByUserId: string | null;
 endedAt: string | null;
 endReason: string | null;
 createdAt: string;
 updatedAt: string;
}

export interface ApiArrangementFourthParty {
 id: string;
 vendorFourthPartyId: string;
 arrangementId: string;
 arrangementServiceName: string;
 arrangementMateriality: string;
 vendorId: string;
 fourthPartyId: string;
 fourthPartyName: string;
 relationshipStatus: ApiClaimStatus;
 status: ApiClaimStatus;
 createdByUserId: string;
 verifiedByUserId: string | null;
 verifiedAt: string | null;
 verificationNote: string | null;
 endedByUserId: string | null;
 endedAt: string | null;
 endReason: string | null;
 createdAt: string;
 updatedAt: string;
}

export interface ApiEvidenceLink {
 id: string;
 parentId: string;
 documentId: string;
 linkedByUserId: string;
 createdAt: string;
 unlinkedByUserId: string | null;
 unlinkedAt: string | null;
 active: boolean;
}

export interface ApiFourthPartyOverview {
 fourthParties: number;
 relationshipsUnverified: number;
 relationshipsConfirmed: number;
 relationshipsRevoked: number;
 relationshipsEnded: number;
 associationsUnverified: number;
 associationsConfirmed: number;
 associationsRevoked: number;
 associationsEnded: number;
 evidenceLinks: number;
 promotions: number;
 dependentSystemNames: number;
}

export interface ApiFourthPartyDetail {
 entity: ApiFourthParty;
 relationships: ApiVendorFourthParty[];
 associations: ApiArrangementFourthParty[];
}

export interface EntityPayload {
 name: string;
 partyType: ApiPartyType;
 description: string | null;
}

export interface RelationshipCreatePayload {
 vendorId: string;
 fourthPartyId: string;
 relationshipType: ApiRelationshipType;
 relationshipExplanation: string | null;
 dataHandled: string | null;
 residency: string | null;
 sourceKind: ApiSourceKind;
 sourceReference: string | null;
}

export interface RelationshipUpdatePayload {
 relationshipType: ApiRelationshipType;
 relationshipExplanation: string | null;
 dataHandled: string | null;
 residency: string | null;
}

export interface PromotePayload {
 dependentSystemId: string;
 name: string;
 partyType: ApiPartyType;
 description: string | null;
 relationshipType: ApiRelationshipType;
 relationshipExplanation: string | null;
 existingFourthPartyId: string | null;
}

export interface ApiPromotion {
 fourthPartyId: string;
 relationshipId: string;
 created: boolean;
}

function paramsOf(filters: Record<string, string | number | undefined>): Record<string, string | number> {
 const params: Record<string, string | number> = {};
 Object.entries(filters).forEach(([key, value]) => {
 if (value !== undefined && value !== '') params[key] = value;
 });
 return params;
}

export const fourthPartiesApi = {
 overview: (signal?: AbortSignal) =>
 api.get<ApiFourthPartyOverview>('/fourth-parties/overview', { signal }),

 list: (partyType?: string, limit = 100, offset = 0, signal?: AbortSignal) =>
 api.get<ApiFourthParty[]>('/fourth-parties', {
 params: paramsOf({ partyType, limit, offset }),
 signal,
 }),

 detail: (id: string, signal?: AbortSignal) =>
 api.get<ApiFourthPartyDetail>(`/fourth-parties/${id}`, { signal }),

 create: (payload: EntityPayload) => api.post<ApiFourthParty>('/fourth-parties', payload),

 update: (id: string, payload: EntityPayload) =>
 api.patch<ApiFourthParty>(`/fourth-parties/${id}`, payload),

 confirmEntity: (id: string, verificationNote: string) =>
 api.post<ApiFourthParty>(`/fourth-parties/${id}/confirm`, { verificationNote }),

 endEntity: (id: string, kind: 'revoke' | 'end', reason: string) =>
 api.post<ApiFourthParty>(`/fourth-parties/${id}/${kind}`, { reason }),

 promote: (payload: PromotePayload) =>
 api.post<ApiPromotion>('/fourth-parties/promote-dependent-system', payload),

 listRelationships: (
 filters: { vendorId?: string; fourthPartyId?: string; status?: string; limit?: number; offset?: number } = {},
 signal?: AbortSignal,
 ) =>
 api.get<ApiVendorFourthParty[]>('/fourth-parties/vendor-relationships', {
 params: paramsOf({ ...filters }),
 signal,
 }),

 createRelationship: (payload: RelationshipCreatePayload) =>
 api.post<ApiVendorFourthParty>('/fourth-parties/vendor-relationships', payload),

 updateRelationship: (id: string, payload: RelationshipUpdatePayload) =>
 api.patch<ApiVendorFourthParty>(`/fourth-parties/vendor-relationships/${id}`, payload),

 confirmRelationship: (id: string, verificationNote: string) =>
 api.post<ApiVendorFourthParty>(`/fourth-parties/vendor-relationships/${id}/confirm`, {
 verificationNote,
 }),

 endRelationship: (id: string, kind: 'revoke' | 'end', reason: string) =>
 api.post<ApiVendorFourthParty>(`/fourth-parties/vendor-relationships/${id}/${kind}`, { reason }),

 relationshipEvidence: (id: string, signal?: AbortSignal) =>
 api.get<ApiEvidenceLink[]>(`/fourth-parties/vendor-relationships/${id}/evidence`, { signal }),

 linkRelationshipEvidence: (id: string, documentId: string) =>
 api.post<ApiEvidenceLink>(`/fourth-parties/vendor-relationships/${id}/evidence`, { documentId }),

 unlinkRelationshipEvidence: (id: string, linkId: string) =>
 api.post<ApiEvidenceLink[]>(`/fourth-parties/vendor-relationships/${id}/evidence/${linkId}/unlink`, {}),

 listAssociations: (
 filters: { arrangementId?: string; vendorFourthPartyId?: string; status?: string; limit?: number; offset?: number } = {},
 signal?: AbortSignal,
 ) =>
 api.get<ApiArrangementFourthParty[]>('/fourth-parties/arrangement-associations', {
 params: paramsOf({ ...filters }),
 signal,
 }),

 createAssociation: (vendorFourthPartyId: string, arrangementId: string) =>
 api.post<ApiArrangementFourthParty>('/fourth-parties/arrangement-associations', {
 vendorFourthPartyId,
 arrangementId,
 }),

 confirmAssociation: (id: string, verificationNote: string) =>
 api.post<ApiArrangementFourthParty>(`/fourth-parties/arrangement-associations/${id}/confirm`, {
 verificationNote,
 }),

 endAssociation: (id: string, kind: 'revoke' | 'end', reason: string) =>
 api.post<ApiArrangementFourthParty>(`/fourth-parties/arrangement-associations/${id}/${kind}`, {
 reason,
 }),

 associationEvidence: (id: string, signal?: AbortSignal) =>
 api.get<ApiEvidenceLink[]>(`/fourth-parties/arrangement-associations/${id}/evidence`, { signal }),

 linkAssociationEvidence: (id: string, documentId: string) =>
 api.post<ApiEvidenceLink>(`/fourth-parties/arrangement-associations/${id}/evidence`, {
 documentId,
 }),

 unlinkAssociationEvidence: (id: string, linkId: string) =>
 api.post<ApiEvidenceLink[]>(
 `/fourth-parties/arrangement-associations/${id}/evidence/${linkId}/unlink`,
 {},
 ),
};

/**
 * Concentration contract — mirrors ConcentrationController (backend,
 * /api/v1/fourth-party-concentration) field for field (M3.8). Read-only:
 * distinct counts over confirmed records only, stored materiality,
 * most-connected ranking (never highest risk), shares always with their
 * denominator. Vendor-associated systems are vendor context, never
 * fourth-party access.
 */

export interface ApiMaterialityCount {
 materiality: string;
 arrangements: number;
}

export interface ApiShare {
 numerator: number;
 denominator: number;
 sharePercent: number | null;
}

export interface ApiConcentrationOverview {
 fourthParties: number;
 fourthPartiesUnverified: number;
 fourthPartiesConfirmed: number;
 fourthPartiesRevoked: number;
 fourthPartiesEnded: number;
 fourthPartiesWithConfirmedVendors: number;
 eligibleRelationships: number;
 excludedRelationships: number;
 eligibleAssociations: number;
 excludedAssociations: number;
 distinctConfirmedVendors: number;
 distinctConfirmedArrangements: number;
 materialityDistribution: ApiMaterialityCount[];
 dependentSystemNames: number;
 gaps: string[];
}

export interface ApiVendorContext {
 vendorId: string;
 vendorName: string;
 vendorStatus: string;
 relationshipIds: string[];
 relationshipTypes: string[];
 sourceKinds: string[];
}

export interface ApiConcentrationEntry {
 fourthPartyId: string;
 name: string;
 partyType: ApiPartyType;
 status: ApiClaimStatus;
 confirmedVendorCount: number;
 confirmedVendors: ApiVendorContext[];
 eligibleRelationshipCount: number;
 excludedRelationshipCount: number;
 confirmedArrangementCount: number;
 eligibleAssociationCount: number;
 excludedAssociationCount: number;
 incompleteCount: number;
 materialityDistribution: ApiMaterialityCount[];
 arrangementShare: ApiShare;
 hasEvidence: boolean;
 evidenceLinkCount: number;
 eligibleRecordsWithoutEvidence: number;
}

export interface ApiConcentrationEntries {
 entries: ApiConcentrationEntry[];
 totalEntries: number;
 limit: number;
 offset: number;
 arrangementDenominator: number;
 gaps: string[];
}

export interface ApiConfirmedArrangement {
 arrangementId: string;
 serviceName: string;
 businessFunction: string | null;
 materiality: string;
 materialityBasis: string | null;
 arrangementStatus: string;
 vendorId: string;
 vendorName: string;
 associationId: string;
 relationshipId: string;
 associationVerifiedByUserId: string | null;
 associationVerifiedAt: string | null;
 associationVerificationNote: string | null;
 relationshipVerifiedByUserId: string | null;
 relationshipVerifiedAt: string | null;
 relationshipVerificationNote: string | null;
 evidenceDocumentIds: string[];
}

export interface ApiVendorAssociatedSystem {
 systemId: string;
 systemName: string;
 systemDescription: string | null;
 systemStatus: string;
 vendorId: string;
 vendorName: string;
 grantId: string;
 privilegeLevel: string;
 accessMethod: string;
 sourceKind: string;
 lifecycleStatus: string;
 verificationStatus: string;
 evidenceDocumentIds: string[];
 provenance: string;
}

export interface ApiMissingInfo {
 unverifiedRelationships: number;
 revokedOrEndedRelationships: number;
 unconfirmedAssociations: number;
 associationsExcludedForRelationship: number;
 arrangementsMissingMateriality: number;
 confirmedVendorsWithoutConfirmedGrants: number;
 eligibleRecordsWithoutEvidence: number;
 dependentSystemNamesOnConfirmedVendors: number;
 notes: string[];
}

export interface ApiConcentrationImpact {
 entry: ApiConcentrationEntry;
 description: string | null;
 confirmedArrangements: ApiConfirmedArrangement[];
 vendorAssociatedSystems: ApiVendorAssociatedSystem[];
 distinctVendorAssociatedSystems: number;
 systemContextExplanation: string;
 explanation: string;
 missingInfo: ApiMissingInfo;
}

export type ConcentrationSort = 'most_connected' | 'arrangements_desc' | 'name_asc';

export const concentrationApi = {
 overview: (signal?: AbortSignal) =>
 api.get<ApiConcentrationOverview>('/fourth-party-concentration/overview', { signal }),

 entries: (
 filters: {
 partyType?: string;
 materiality?: string;
 sort?: ConcentrationSort;
 limit?: number;
 offset?: number;
 } = {},
 signal?: AbortSignal,
 ) =>
 api.get<ApiConcentrationEntries>('/fourth-party-concentration/entries', {
 params: paramsOf({ ...filters }),
 signal,
 }),

 impact: (fourthPartyId: string, signal?: AbortSignal) =>
 api.get<ApiConcentrationImpact>(`/fourth-party-concentration/${fourthPartyId}/impact`, {
 signal,
 }),
};

/**
 * Risk Trajectory contract — mirrors TrajectoryController (backend,
 * /api/v1/risk-trajectory) field for field (M3.9). Historical, read-only
 * replay of audit events. Every response carries coverage; when history is
 * incomplete, series points and net change are withheld by the server and
 * only the timeline is shown. No score, no forecast.
 */

export type TrajectoryMetric =
 | 'confirmed_fourth_parties'
 | 'confirmed_vendor_relationships'
 | 'confirmed_arrangement_associations'
 | 'materiality_distribution'
 | 'vendor_associated_systems';

export interface ApiTrajectoryCoverage {
 complete: boolean;
 earliestEventAt: string | null;
 latestEventAt: string | null;
 relevantEventCount: number;
 truncated: boolean;
 integrity: { verified: boolean; firstBadSeq: number | null };
 reasons: string[];
 conflicts: string[];
}

export interface ApiTrajectoryOverview {
 coverage: ApiTrajectoryCoverage;
 current: {
 confirmedFourthParties: number;
 confirmedVendorRelationships: number;
 confirmedArrangementAssociations: number;
 distinctConfirmedVendors: number;
 arrangementsWithConfirmedAssociation: number;
 materialityDistribution: Record<string, number>;
 vendorAssociatedSystems: number;
 };
 changeCountsByCategory: Record<string, number>;
 netChanges: { metric: string; startValue: number; endValue: number; netChange: number }[];
 notes: string[];
}

export interface ApiTrajectoryEvent {
 seq: number;
 at: string;
 action: string;
 category: string;
 classification: string;
 entityType: string;
 entityId: string | null;
 actorId: string | null;
 fields: Record<string, string>;
}

export interface ApiTrajectoryEvents {
 coverage: ApiTrajectoryCoverage;
 events: ApiTrajectoryEvent[];
 total: number;
 limit: number;
 offset: number;
}

export interface ApiTrajectorySeriesPoint {
 at: string;
 value: number;
 distribution: Record<string, number> | null;
}

export interface ApiTrajectorySeries {
 coverage: ApiTrajectoryCoverage;
 metric: string;
 from: string | null;
 to: string | null;
 bucketedDaily: boolean;
 points: ApiTrajectorySeriesPoint[];
 startValue: number | null;
 endValue: number | null;
 netChange: number | null;
 explanation: string;
}

export interface ApiTrajectoryEntityHistory {
 coverage: ApiTrajectoryCoverage;
 entityType: string;
 entityId: string;
 currentStatus: string | null;
 statusIntervals: { status: string; from: string; to: string | null }[];
 events: ApiTrajectoryEvent[];
 eventsTruncated: boolean;
 distinctVendorSeries: ApiTrajectorySeriesPoint[] | null;
 notes: string[];
}

export const trajectoryApi = {
 overview: (signal?: AbortSignal) =>
 api.get<ApiTrajectoryOverview>('/risk-trajectory/overview', { signal }),

 events: (
 filters: {
 from?: string;
 to?: string;
 category?: string;
 entityType?: string;
 entityId?: string;
 limit?: number;
 offset?: number;
 } = {},
 signal?: AbortSignal,
 ) =>
 api.get<ApiTrajectoryEvents>('/risk-trajectory/events', {
 params: paramsOf({ ...filters }),
 signal,
 }),

 series: (
 metric: TrajectoryMetric,
 range: { from?: string; to?: string } = {},
 signal?: AbortSignal,
 ) =>
 api.get<ApiTrajectorySeries>('/risk-trajectory/series', {
 params: paramsOf({ metric, ...range }),
 signal,
 }),

 entityHistory: (entityType: string, entityId: string, signal?: AbortSignal) =>
 api.get<ApiTrajectoryEntityHistory>(`/risk-trajectory/entities/${entityType}/${entityId}`, {
 signal,
 }),
};
