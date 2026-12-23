// src/features/fourth-parties/service.ts
import {
 fourthPartiesApi,
 type ApiArrangementFourthParty,
 type ApiClaimStatus,
 type ApiEvidenceLink,
 type ApiFourthParty,
 type ApiFourthPartyDetail,
 type ApiFourthPartyOverview,
 type ApiVendorFourthParty,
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
