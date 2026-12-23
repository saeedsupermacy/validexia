// src/features/fourth-parties/service.ts
import {
 concentrationApi,
 fourthPartiesApi,
 trajectoryApi,
 type ApiArrangementFourthParty,
 type ApiClaimStatus,
 type ApiEvidenceLink,
 type ApiFourthParty,
 type ApiFourthPartyDetail,
 type ApiFourthPartyOverview,
 type ApiVendorFourthParty,
 type ApiConcentrationEntries,
 type ApiConcentrationEntry,
 type ApiConcentrationImpact,
 type ApiConcentrationOverview,
 type ConcentrationSort,
 type ApiTrajectoryCoverage,
 type ApiTrajectoryEntityHistory,
 type ApiTrajectoryEvents,
 type ApiTrajectoryOverview,
 type ApiTrajectorySeries,
 type TrajectoryMetric,
} from './api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';

/**
 * Adapter seam between the Fourth Parties UI and the real backend. No
 * demo data and no fallback: a failed load surfaces as a retryable error
 * state, and server records are validated before rendering — a malformed
 * payload fails honestly instead of rendering as fourth-party data.
 */

const STATUSES: readonly string[] = ['UNVERIFIED', 'CONFIRMED', 'REVOKED', 'ENDED'];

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

function requireStatus(record: Record<string, unknown>, what: string): ApiClaimStatus {
 const value = requireString(record, 'status', what);
 if (!STATUSES.includes(value)) throw new Error(`${what} has an unknown status ${value}`);
 return value as ApiClaimStatus;
}

function parseEntity(raw: unknown): ApiFourthParty {
 const record = asRecord(raw, 'fourth party');
 requireString(record, 'id', 'fourth party');
 requireString(record, 'name', 'fourth party');
 requireString(record, 'partyType', 'fourth party');
 requireStatus(record, 'fourth party');
 return raw as ApiFourthParty;
}

function parseRelationship(raw: unknown): ApiVendorFourthParty {
 const record = asRecord(raw, 'vendor relationship');
 requireString(record, 'id', 'vendor relationship');
 requireString(record, 'vendorId', 'vendor relationship');
 requireString(record, 'fourthPartyId', 'vendor relationship');
 requireStatus(record, 'vendor relationship');
 return raw as ApiVendorFourthParty;
}

function parseAssociation(raw: unknown): ApiArrangementFourthParty {
 const record = asRecord(raw, 'arrangement association');
 requireString(record, 'id', 'arrangement association');
 requireString(record, 'arrangementId', 'arrangement association');
 requireStatus(record, 'arrangement association');
 return raw as ApiArrangementFourthParty;
}

function parseList<T>(raw: unknown, what: string, parse: (item: unknown) => T): T[] {
 if (!Array.isArray(raw)) throw new Error(`${what} is not a list`);
 return raw.map(parse);
}

export interface FourthPartiesLoad {
 overview: ApiFourthPartyOverview;
 entities: ApiFourthParty[];
 relationships: ApiVendorFourthParty[];
 tenant: TenantContext;
}

export const PAGE_SIZE = 100;

export async function loadFourthParties(
 signal?: AbortSignal,
 entityOffset = 0,
 relationshipOffset = 0,
 relationshipStatus?: string,
 vendorId?: string,
): Promise<FourthPartiesLoad> {
 const tenant = await ensureTenantContext();
 const [overview, entities, relationships] = await Promise.all([
 fourthPartiesApi.overview(signal),
 fourthPartiesApi.list(undefined, PAGE_SIZE, entityOffset, signal),
 fourthPartiesApi.listRelationships(
 { limit: PAGE_SIZE, offset: relationshipOffset, status: relationshipStatus, vendorId },
 signal,
 ),
 ]);
 const overviewRecord = asRecord(overview, 'fourth-party overview');
 for (const field of ['fourthParties', 'relationshipsUnverified', 'relationshipsConfirmed']) {
 if (typeof overviewRecord[field] !== 'number') {
 throw new Error(`fourth-party overview has an invalid ${field}`);
 }
 }
 return {
 overview,
 entities: parseList(entities, 'fourth parties', parseEntity),
 relationships: parseList(relationships, 'vendor relationships', parseRelationship),
 tenant,
 };
}

export async function loadDetail(id: string, signal?: AbortSignal): Promise<ApiFourthPartyDetail> {
 await ensureTenantContext();
 const detail = await fourthPartiesApi.detail(id, signal);
 const record = asRecord(detail, 'fourth-party detail');
 return {
 entity: parseEntity(record.entity),
 relationships: parseList(record.relationships, 'vendor relationships', parseRelationship),
 associations: parseList(record.associations, 'arrangement associations', parseAssociation),
 };
}

export async function loadVendorRelationships(
 vendorId: string,
 signal?: AbortSignal,
): Promise<{ relationships: ApiVendorFourthParty[]; tenant: TenantContext }> {
 const tenant = await ensureTenantContext();
 // Page through every relationship: claims beyond one page must stay
 // inspectable/actionable and promoted legacy names must not resurface.
 const all: ApiVendorFourthParty[] = [];
 for (let offset = 0; ; offset += 500) {
 const page = parseList(
 await fourthPartiesApi.listRelationships({ vendorId, limit: 500, offset }, signal),
 'vendor relationships',
 parseRelationship,
 );
 all.push(...page);
 if (page.length < 500) break;
 }
 return { relationships: all, tenant };
}

export async function loadArrangementAssociations(
 arrangementId: string,
 signal?: AbortSignal,
): Promise<{ associations: ApiArrangementFourthParty[]; tenant: TenantContext }> {
 const tenant = await ensureTenantContext();
 const associations = await fourthPartiesApi.listAssociations({ arrangementId, limit: 500 }, signal);
 return {
 associations: parseList(associations, 'arrangement associations', parseAssociation),
 tenant,
 };
}

export function parseEvidenceLinks(raw: unknown): ApiEvidenceLink[] {
 return parseList(raw, 'evidence links', item => {
 const record = asRecord(item, 'evidence link');
 requireString(record, 'id', 'evidence link');
 requireString(record, 'documentId', 'evidence link');
 return item as ApiEvidenceLink;
 });
}

export const apiErrorMessage = (error: unknown): string => normalizeApiError(error).message;

/**
 * Confirmation is owner/admin only and never by the proposer. The API
 * enforces this; the UI uses the same rule to avoid offering a confirm
 * action that cannot succeed.
 */
export function canConfirm(
 tenant: TenantContext | null,
 createdByUserId: string,
 status: ApiClaimStatus,
): boolean {
 if (!tenant || status !== 'UNVERIFIED') return false;
 if (tenant.role !== 'owner' && tenant.role !== 'admin') return false;
 return tenant.userId !== createdByUserId;
}

export function isTerminal(status: ApiClaimStatus): boolean {
 return status === 'REVOKED' || status === 'ENDED';
}

export const PARTY_TYPE_LABELS: Record<string, string> = {
 SUBPROCESSOR: 'Sub-processor',
 DATA_PROCESSOR: 'Data processor',
 CLOUD_INFRASTRUCTURE_PROVIDER: 'Cloud infrastructure provider',
 SAAS_TECHNOLOGY_PROVIDER: 'SaaS / technology provider',
 PROFESSIONAL_SERVICES_PROVIDER: 'Professional services provider',
 OTHER: 'Other',
};

export const RELATIONSHIP_TYPE_LABELS: Record<string, string> = {
 SUBCONTRACTOR: 'Subcontractor',
 SUBPROCESSOR: 'Sub-processor',
 SERVICE_PROVIDER: 'Service provider',
 TECHNOLOGY_PROVIDER: 'Technology provider',
 INFRASTRUCTURE_PROVIDER: 'Infrastructure provider',
 OTHER: 'Other',
};

export const SOURCE_KIND_LABELS: Record<string, string> = {
 CUSTOMER_ENTERED: 'Customer entered',
 VENDOR_PROVIDED: 'Vendor provided',
 VENDOR_DEPENDENT_SYSTEM_PROMOTION: 'Promoted dependent-system name',
 DOCUMENT_EXTRACTED: 'Document extracted',
 EXTERNAL_INGESTION: 'External ingestion',
 UNKNOWN: 'Unknown source',
};

export function statusLabel(status: ApiClaimStatus): string {
 return status.charAt(0) + status.slice(1).toLowerCase();
}

/** Confirmed-with-evidence vs confirmed-on-basis-only vs unverified. */
export function confirmationBasis(
 status: ApiClaimStatus,
 activeEvidenceCount: number | null,
): string {
 if (status !== 'CONFIRMED') return statusLabel(status);
 if (activeEvidenceCount === null) return 'Confirmed';
 return activeEvidenceCount > 0 ? 'Confirmed · with evidence' : 'Confirmed · basis only';
}

/**
 * Concentration loaders (M3.8). Same fail-closed rule as the M3.7 loaders:
 * payloads are validated before rendering — a malformed metric fails
 * honestly instead of rendering as concentration data. No demo fallback.
 */

function requireNumber(record: Record<string, unknown>, field: string, what: string): number {
 const value = record[field];
 if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) {
 throw new Error(`${what} has an invalid ${field}`);
 }
 return value;
}

function parseEntry(raw: unknown): ApiConcentrationEntry {
 const record = asRecord(raw, 'concentration entry');
 requireString(record, 'fourthPartyId', 'concentration entry');
 requireString(record, 'name', 'concentration entry');
 requireString(record, 'partyType', 'concentration entry');
 requireStatus(record, 'concentration entry');
 requireNumber(record, 'confirmedVendorCount', 'concentration entry');
 requireNumber(record, 'confirmedArrangementCount', 'concentration entry');
 requireNumber(record, 'incompleteCount', 'concentration entry');
 if (!Array.isArray(record.confirmedVendors)) {
 throw new Error('concentration entry has invalid confirmedVendors');
 }
 if (!Array.isArray(record.materialityDistribution)) {
 throw new Error('concentration entry has invalid materialityDistribution');
 }
 const share = asRecord(record.arrangementShare, 'arrangement share');
 requireNumber(share, 'numerator', 'arrangement share');
 requireNumber(share, 'denominator', 'arrangement share');
 if (share.sharePercent !== null && typeof share.sharePercent !== 'number') {
 throw new Error('arrangement share has an invalid sharePercent');
 }
 if (share.denominator === 0 && share.sharePercent !== null) {
 throw new Error('arrangement share shows a percentage without a denominator');
 }
 return raw as ApiConcentrationEntry;
}

export async function loadConcentrationOverview(
 signal?: AbortSignal,
): Promise<ApiConcentrationOverview> {
 await ensureTenantContext();
 const overview = await concentrationApi.overview(signal);
 const record = asRecord(overview, 'concentration overview');
 for (const field of [
 'fourthParties',
 'fourthPartiesWithConfirmedVendors',
 'eligibleRelationships',
 'excludedRelationships',
 'eligibleAssociations',
 'excludedAssociations',
 'distinctConfirmedVendors',
 'distinctConfirmedArrangements',
 ]) {
 requireNumber(record, field, 'concentration overview');
 }
 if (!Array.isArray(record.materialityDistribution) || !Array.isArray(record.gaps)) {
 throw new Error('concentration overview has invalid distribution or gaps');
 }
 return overview;
}

export async function loadConcentrationEntries(
 filters: {
 partyType?: string;
 materiality?: string;
 sort?: ConcentrationSort;
 limit?: number;
 offset?: number;
 },
 signal?: AbortSignal,
): Promise<ApiConcentrationEntries> {
 await ensureTenantContext();
 const result = await concentrationApi.entries(filters, signal);
 const record = asRecord(result, 'concentration entries');
 requireNumber(record, 'totalEntries', 'concentration entries');
 requireNumber(record, 'arrangementDenominator', 'concentration entries');
 return {
 ...result,
 entries: parseList(record.entries, 'concentration entries', parseEntry),
 };
}

export async function loadConcentrationImpact(
 fourthPartyId: string,
 signal?: AbortSignal,
): Promise<ApiConcentrationImpact> {
 await ensureTenantContext();
 const impact = await concentrationApi.impact(fourthPartyId, signal);
 const record = asRecord(impact, 'concentration impact');
 parseEntry(record.entry);
 if (!Array.isArray(record.confirmedArrangements)) {
 throw new Error('concentration impact has invalid confirmedArrangements');
 }
 if (!Array.isArray(record.vendorAssociatedSystems)) {
 throw new Error('concentration impact has invalid vendorAssociatedSystems');
 }
 requireString(record, 'systemContextExplanation', 'concentration impact');
 requireString(record, 'explanation', 'concentration impact');
 const missing = asRecord(record.missingInfo, 'missing info');
 if (!Array.isArray(missing.notes)) throw new Error('missing info has invalid notes');
 return impact;
}

/** HTTP status behind an API error, for distinct permission states. */
export const apiErrorStatus = (error: unknown): number => normalizeApiError(error).status;


/**
 * Trajectory loaders (M3.9). Same fail-closed validation: coverage must be
 * present and well-formed, and an incomplete history must never arrive
 * with series points or net change attached — if it does, fail honestly
 * instead of rendering a trend the server said to withhold. No demo
 * history, ever.
 */

function parseCoverage(raw: unknown): ApiTrajectoryCoverage {
 const record = asRecord(raw, 'trajectory coverage');
 if (typeof record.complete !== 'boolean') {
 throw new Error('trajectory coverage has an invalid complete flag');
 }
 requireNumber(record, 'relevantEventCount', 'trajectory coverage');
 if (!Array.isArray(record.reasons) || !Array.isArray(record.conflicts)) {
 throw new Error('trajectory coverage has invalid reasons or conflicts');
 }
 const integrity = asRecord(record.integrity, 'trajectory integrity');
 if (typeof integrity.verified !== 'boolean') {
 throw new Error('trajectory integrity has an invalid verified flag');
 }
 if (record.complete && record.reasons.length > 0) {
 throw new Error('trajectory coverage claims complete with reasons attached');
 }
 return raw as ApiTrajectoryCoverage;
}

export async function loadTrajectoryOverview(
 signal?: AbortSignal,
): Promise<ApiTrajectoryOverview> {
 await ensureTenantContext();
 const overview = await trajectoryApi.overview(signal);
 const record = asRecord(overview, 'trajectory overview');
 const coverage = parseCoverage(record.coverage);
 const current = asRecord(record.current, 'trajectory current counts');
 for (const field of [
 'confirmedFourthParties',
 'confirmedVendorRelationships',
 'confirmedArrangementAssociations',
 'vendorAssociatedSystems',
 ]) {
 requireNumber(current, field, 'trajectory current counts');
 }
 if (!Array.isArray(record.netChanges) || !Array.isArray(record.notes)) {
 throw new Error('trajectory overview has invalid netChanges or notes');
 }
 if (!coverage.complete && record.netChanges.length > 0) {
 throw new Error('trajectory overview carries net change on incomplete history');
 }
 return overview;
}

export async function loadTrajectoryEvents(
 filters: {
 from?: string;
 to?: string;
 category?: string;
 entityType?: string;
 entityId?: string;
 limit?: number;
 offset?: number;
 },
 signal?: AbortSignal,
): Promise<ApiTrajectoryEvents> {
 await ensureTenantContext();
 const result = await trajectoryApi.events(filters, signal);
 const record = asRecord(result, 'trajectory events');
 parseCoverage(record.coverage);
 requireNumber(record, 'total', 'trajectory events');
 if (!Array.isArray(record.events)) throw new Error('trajectory events is not a list');
 for (const raw of record.events) {
 const event = asRecord(raw, 'trajectory event');
 requireNumber(event, 'seq', 'trajectory event');
 requireString(event, 'at', 'trajectory event');
 requireString(event, 'action', 'trajectory event');
 requireString(event, 'category', 'trajectory event');
 }
 return result;
}

export async function loadTrajectorySeries(
 metric: TrajectoryMetric,
 range: { from?: string; to?: string },
 signal?: AbortSignal,
): Promise<ApiTrajectorySeries> {
 await ensureTenantContext();
 const series = await trajectoryApi.series(metric, range, signal);
 const record = asRecord(series, 'trajectory series');
 const coverage = parseCoverage(record.coverage);
 if (!Array.isArray(record.points)) throw new Error('trajectory series points is not a list');
 if (!coverage.complete && (record.points.length > 0 || record.netChange !== null)) {
 throw new Error('trajectory series carries a trend on incomplete history');
 }
 for (const raw of record.points) {
 const point = asRecord(raw, 'trajectory series point');
 requireString(point, 'at', 'trajectory series point');
 requireNumber(point, 'value', 'trajectory series point');
 }
 return series;
}

export async function loadTrajectoryEntityHistory(
 entityType: string,
 entityId: string,
 signal?: AbortSignal,
): Promise<ApiTrajectoryEntityHistory> {
 await ensureTenantContext();
 const history = await trajectoryApi.entityHistory(entityType, entityId, signal);
 const record = asRecord(history, 'trajectory entity history');
 parseCoverage(record.coverage);
 if (!Array.isArray(record.events) || !Array.isArray(record.statusIntervals)) {
 throw new Error('trajectory entity history has invalid events or intervals');
 }
 return history;
}
