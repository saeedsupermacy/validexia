// src/features/dependencies/service.ts
import {
 dependenciesApi,
 type ApiDependencyDetail,
 type ApiDependencyOverview,
 type ApiEntitySummary,
 type ApiRelationship,
 type DependencyFilters,
} from './api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';

/**
 * Adapter seam between the Dependency Intelligence UI and the real
 * backend. Like the arrangements register there is no demo data and no
 * fallback: a failed load surfaces as a retryable error state, and every
 * server record is validated before the UI renders it — a malformed
 * payload fails honestly instead of rendering as dependency data.
 */

const RELATIONSHIP_TYPES: readonly string[] = ['arrangement_vendor', 'vendor_system_access'];
const ENTITY_TYPES: readonly string[] = ['arrangement', 'vendor', 'internal_system'];
const COUNT_FIELDS = [
 'arrangements', 'materialArrangements', 'vendors', 'internalSystems',
 'recordedAccessRelationships', 'activeGrants', 'suspendedGrants', 'revokedGrants',
 'unverifiedGrants', 'confirmedGrants', 'rejectedGrants', 'grantsWithoutEvidence',
 'vendorsWithNoRecordedGrant', 'systemsWithNoRecordedGrant', 'vendorsOnMultipleSystems',
] as const;

function asRecord(raw: unknown, what: string): Record<string, unknown> {
 if (raw === null || typeof raw !== 'object') throw new Error(`${what} is not an object`);
 return raw as Record<string, unknown>;
}

function requireString(record: Record<string, unknown>, field: string, what: string): string {
 const value = record[field];
 if (typeof value !== 'string' || value.length === 0) {
 throw new Error(`${what} is missing a valid ${field}`);
 }
 return value;
}

function nullableString(record: Record<string, unknown>, field: string, what: string): string | null {
 const value = record[field];
 if (value === null) return null;
 if (typeof value === 'string') return value;
 throw new Error(`${what} has an invalid ${field}`);
}

function requireCount(record: Record<string, unknown>, field: string, what: string): number {
 const value = record[field];
 if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) {
 throw new Error(`${what} has an invalid ${field}`);
 }
 return value;
}

function stringList(raw: unknown, what: string): string[] {
 if (!Array.isArray(raw) || raw.some(item => typeof item !== 'string')) {
 throw new Error(`${what} is not a list of strings`);
 }
 return raw as string[];
}

export function parseRelationship(raw: unknown): ApiRelationship {
 const record = asRecord(raw, 'relationship record');
 const type = requireString(record, 'type', 'relationship record');
 if (!RELATIONSHIP_TYPES.includes(type)) {
 throw new Error(`relationship record has an unknown type: ${type}`);
 }
 const sourceType = requireString(record, 'sourceType', 'relationship record');
 const targetType = requireString(record, 'targetType', 'relationship record');
 if (!ENTITY_TYPES.includes(sourceType) || !ENTITY_TYPES.includes(targetType)) {
 throw new Error('relationship record has an unknown entity type');
 }
 return {
 id: requireString(record, 'id', 'relationship record'),
 type: type as ApiRelationship['type'],
 sourceType: sourceType as ApiRelationship['sourceType'],
 sourceId: requireString(record, 'sourceId', 'relationship record'),
 sourceName: requireString(record, 'sourceName', 'relationship record'),
 targetType: targetType as ApiRelationship['targetType'],
 targetId: requireString(record, 'targetId', 'relationship record'),
 targetName: requireString(record, 'targetName', 'relationship record'),
 status: requireString(record, 'status', 'relationship record'),
 verificationStatus: nullableString(record, 'verificationStatus', 'relationship record'),
 privilegeLevel: nullableString(record, 'privilegeLevel', 'relationship record'),
 accessMethod: nullableString(record, 'accessMethod', 'relationship record'),
 sourceKind: nullableString(record, 'sourceKind', 'relationship record'),
 materiality: nullableString(record, 'materiality', 'relationship record'),
 evidenceDocumentIds: stringList(record.evidenceDocumentIds, 'evidenceDocumentIds'),
 provenance: requireString(record, 'provenance', 'relationship record'),
 createdAt: requireString(record, 'createdAt', 'relationship record'),
 updatedAt: requireString(record, 'updatedAt', 'relationship record'),
 };
}

export function parseEntitySummary(raw: unknown): ApiEntitySummary {
 const record = asRecord(raw, 'entity summary');
 const type = requireString(record, 'type', 'entity summary');
 if (!ENTITY_TYPES.includes(type)) throw new Error(`entity summary has an unknown type: ${type}`);
 return {
 type: type as ApiEntitySummary['type'],
 id: requireString(record, 'id', 'entity summary'),
 name: requireString(record, 'name', 'entity summary'),
 status: requireString(record, 'status', 'entity summary'),
 detail: nullableString(record, 'detail', 'entity summary'),
 createdAt: requireString(record, 'createdAt', 'entity summary'),
 updatedAt: requireString(record, 'updatedAt', 'entity summary'),
 };
}

export function parseOverview(raw: unknown): ApiDependencyOverview {
 const record = asRecord(raw, 'dependency overview');
 const countsRecord = asRecord(record.counts, 'dependency counts');
 const counts = Object.fromEntries(
 COUNT_FIELDS.map(field => [field, requireCount(countsRecord, field, 'dependency counts')]),
 ) as unknown as ApiDependencyOverview['counts'];
 if (!Array.isArray(record.relationships)) {
 throw new Error('dependency overview relationships is not a list');
 }
 return {
 counts,
 relationships: record.relationships.map(parseRelationship),
 totalRelationships: requireCount(record, 'totalRelationships', 'dependency overview'),
 limit: requireCount(record, 'limit', 'dependency overview'),
 offset: requireCount(record, 'offset', 'dependency overview'),
 gaps: stringList(record.gaps, 'dependency overview gaps'),
 };
}

export function parseDetail(raw: unknown): ApiDependencyDetail {
 const record = asRecord(raw, 'dependency detail');
 if (!Array.isArray(record.relationships) || !Array.isArray(record.related)
 || !Array.isArray(record.vendorAccessRelationships)) {
 throw new Error('dependency detail is missing relationship lists');
 }
 return {
 entity: parseEntitySummary(record.entity),
 relationships: record.relationships.map(parseRelationship),
 related: record.related.map(parseEntitySummary),
 vendorAccessRelationships: record.vendorAccessRelationships.map(parseRelationship),
 gaps: stringList(record.gaps, 'dependency detail gaps'),
 };
}

export interface OverviewResult {
 overview: ApiDependencyOverview;
 tenant: TenantContext;
}

export async function loadOverview(
 filters: DependencyFilters,
 signal?: AbortSignal,
): Promise<OverviewResult> {
 // Tenant resolution is shared app-wide; never tie it to this request's
 // abort signal, or a StrictMode remount can inherit an aborted lookup.
 const tenant = await ensureTenantContext();
 const overview = parseOverview(await dependenciesApi.overview(filters, signal));
 return { overview, tenant };
}

export async function loadDetail(
 type: 'vendor' | 'arrangement' | 'internal_system',
 id: string,
 signal?: AbortSignal,
): Promise<ApiDependencyDetail> {
 await ensureTenantContext();
 const raw = type === 'vendor'
 ? await dependenciesApi.vendorDetail(id, signal)
 : type === 'arrangement'
 ? await dependenciesApi.arrangementDetail(id, signal)
 : await dependenciesApi.systemDetail(id, signal);
 return parseDetail(raw);
}

/** User-facing message for any API failure (the backend's messages are accurate). */
export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}
