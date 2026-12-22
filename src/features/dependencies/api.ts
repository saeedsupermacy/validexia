// src/features/dependencies/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors DependencyController (backend,
 * /api/v1/dependencies) field for field (M3.6).
 *
 * Vendor Dependency Intelligence is a read-only projection of recorded
 * relationships only: arrangement -> vendor (register foreign key) and
 * vendor -> internal system (access grant record). There is no recorded
 * arrangement-to-system relationship, so none is ever shown; a vendor
 * with no recorded grant is reported as exactly that, never as having no
 * system access. No risk score is computed anywhere in this contract.
 */

export type ApiRelationshipType = 'arrangement_vendor' | 'vendor_system_access';
export type ApiEntityType = 'arrangement' | 'vendor' | 'internal_system';

export interface ApiRelationship {
 id: string;
 type: ApiRelationshipType;
 sourceType: ApiEntityType;
 sourceId: string;
 sourceName: string;
 targetType: ApiEntityType;
 targetId: string;
 targetName: string;
 /** Arrangement lifecycle (Active/Ended) or grant lifecycle (Active/Suspended/Revoked). */
 status: string;
 verificationStatus: string | null;
 privilegeLevel: string | null;
 accessMethod: string | null;
 sourceKind: string | null;
 /** Firm's recorded materiality determination (arrangement relationships only). */
 materiality: string | null;
 evidenceDocumentIds: string[];
 provenance: string;
 createdAt: string;
 updatedAt: string;
}

export interface ApiDependencyCounts {
 arrangements: number;
 materialArrangements: number;
 vendors: number;
 internalSystems: number;
 recordedAccessRelationships: number;
 activeGrants: number;
 suspendedGrants: number;
 revokedGrants: number;
 unverifiedGrants: number;
 confirmedGrants: number;
 rejectedGrants: number;
 grantsWithoutEvidence: number;
 vendorsWithNoRecordedGrant: number;
 systemsWithNoRecordedGrant: number;
 vendorsOnMultipleSystems: number;
}

export interface ApiDependencyOverview {
 counts: ApiDependencyCounts;
 relationships: ApiRelationship[];
 totalRelationships: number;
 limit: number;
 offset: number;
 gaps: string[];
}

export interface ApiEntitySummary {
 type: ApiEntityType;
 id: string;
 name: string;
 status: string;
 detail: string | null;
 createdAt: string;
 updatedAt: string;
}

export interface ApiDependencyDetail {
 entity: ApiEntitySummary;
 relationships: ApiRelationship[];
 related: ApiEntitySummary[];
 /** Arrangement detail only: the vendor's access relationships, never the arrangement's systems. */
 vendorAccessRelationships: ApiRelationship[];
 gaps: string[];
}

export interface DependencyFilters {
 vendorId?: string;
 arrangementId?: string;
 systemId?: string;
 status?: string;
 privilegeLevel?: string;
 accessMethod?: string;
 limit?: number;
 offset?: number;
}

export const dependenciesApi = {
 overview: (filters: DependencyFilters = {}, signal?: AbortSignal) => {
 const params: Record<string, string | number> = {};
 Object.entries(filters).forEach(([key, value]) => {
 if (value !== undefined && value !== '') params[key] = value;
 });
 return api.get<ApiDependencyOverview>('/dependencies/overview', { params, signal });
 },

 vendorDetail: (id: string, signal?: AbortSignal) =>
 api.get<ApiDependencyDetail>(`/dependencies/vendors/${id}`, { signal }),

 arrangementDetail: (id: string, signal?: AbortSignal) =>
 api.get<ApiDependencyDetail>(`/dependencies/arrangements/${id}`, { signal }),

 systemDetail: (id: string, signal?: AbortSignal) =>
 api.get<ApiDependencyDetail>(`/dependencies/systems/${id}`, { signal }),
};
