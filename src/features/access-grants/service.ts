// src/features/access-grants/service.ts
import {
 accessGrantsApi,
 type ApiAccessGrant,
 type ApiEvidenceLink,
 type GrantCreatePayload,
 type GrantDiscoveryPayload,
 type GrantFilters,
} from './api';
import { vendorsApi, type ApiVendor } from '../vendors/api';
import { internalSystemsApi, type ApiInternalSystem } from '../internal-systems/api';
import { documentsApi, type ApiDocument } from '../documents/api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';

/**
 * Adapter seam between the Access Grants UI and the real backend.
 *
 * Like the internal-systems inventory, this workspace has NO demo fallback:
 * vendors, systems, and grants all come from the tenant's real API records,
 * and a failed load surfaces as a retryable error state. Mutations resolve
 * with the server's returned view; the UI never simulates a transition.
 */

export interface GrantsResult {
 grants: ApiAccessGrant[];
 tenant: TenantContext;
}

export interface ReferenceData {
 vendors: ApiVendor[];
 systems: ApiInternalSystem[];
}

/** Short, honest label for a user UUID — never an invented name. */
export function userLabel(userId: string | null): string {
 if (!userId) return '—';
 return `User ${userId.slice(0, 8)}…`;
}

/** Whether the session's tenant role may confirm/reject (owner or admin).
 *  A usability aid only — the backend enforces the rule on every call. */
export function canModerate(tenant: TenantContext | null): boolean {
 const role = (tenant?.role ?? '').toLowerCase();
 return role === 'owner' || role === 'admin';
}

/** Load grants from the real API, with the controller's server-side filters. */
export async function loadAccessGrants(
 filters: GrantFilters = {},
 signal?: AbortSignal,
): Promise<GrantsResult> {
 const tenant = await ensureTenantContext(signal);
 const grants = await accessGrantsApi.list(filters, signal);
 return { grants, tenant };
}

/** Vendors and internal systems for selectors and name resolution — the
 *  tenant's actual records only, from their own real endpoints. */
export async function loadReferenceData(signal?: AbortSignal): Promise<ReferenceData> {
 await ensureTenantContext(signal);
 const [vendors, systems] = await Promise.all([
 vendorsApi.list(signal),
 internalSystemsApi.list(signal),
 ]);
 return { vendors, systems };
}

export async function createAccessGrant(payload: GrantCreatePayload): Promise<ApiAccessGrant> {
 await ensureTenantContext();
 return accessGrantsApi.create(payload);
}

export async function recordDiscoveredGrant(payload: GrantDiscoveryPayload): Promise<ApiAccessGrant> {
 await ensureTenantContext();
 return accessGrantsApi.recordDiscovery(payload);
}

export async function confirmAccessGrant(id: string): Promise<ApiAccessGrant> {
 await ensureTenantContext();
 return accessGrantsApi.confirm(id);
}

export async function rejectAccessGrant(id: string, reason: string): Promise<ApiAccessGrant> {
 await ensureTenantContext();
 return accessGrantsApi.reject(id, reason);
}

export async function suspendAccessGrant(id: string, reason: string): Promise<ApiAccessGrant> {
 await ensureTenantContext();
 return accessGrantsApi.suspend(id, reason);
}

export async function reinstateAccessGrant(id: string): Promise<ApiAccessGrant> {
 await ensureTenantContext();
 return accessGrantsApi.reinstate(id);
}

export async function revokeAccessGrant(id: string, reason: string): Promise<ApiAccessGrant> {
 await ensureTenantContext();
 return accessGrantsApi.revoke(id, reason);
}

/** Every evidence link for a grant — active and historical (unlinked)
 *  alike, in the server's order. A grant with no links resolves to []. */
export async function loadGrantEvidence(
 grantId: string,
 signal?: AbortSignal,
): Promise<ApiEvidenceLink[]> {
 await ensureTenantContext(signal);
 return accessGrantsApi.listEvidence(grantId, signal);
}

/** Link a whole document to a grant. Resolves with the server's created
 *  link view; eligibility refusals reject with the server's error. */
export async function linkGrantEvidence(
 grantId: string,
 documentId: string,
): Promise<ApiEvidenceLink> {
 await ensureTenantContext();
 return accessGrantsApi.linkEvidence(grantId, { documentId });
}

/** Unlink by the link's exact ID. Resolves with the server's updated
 *  view — the same link, now inactive; the record is preserved. */
export async function unlinkGrantEvidence(
 grantId: string,
 linkId: string,
): Promise<ApiEvidenceLink> {
 await ensureTenantContext();
 return accessGrantsApi.unlinkEvidence(grantId, linkId);
}

/** The tenant's documents, unfiltered. Tenant scoping happens on the
 *  server; eligibility for a specific grant is applied client-side by
 *  eligibleDocuments (presentation only — see its note). */
export async function loadTenantDocuments(signal?: AbortSignal): Promise<ApiDocument[]> {
 await ensureTenantContext(signal);
 return documentsApi.list(undefined, signal);
}

/**
 * Documents that may be OFFERED for linking to this grant. This mirrors
 * the backend's rules for presentation only — the server re-checks every
 * rule on POST and its answer is authoritative:
 *
 * - processing status exactly 'Ready';
 * - tenant-level (vendorId null) or belonging to the grant's vendor —
 *   a document belonging to another vendor is never offered;
 * - not already actively linked to this grant. A document whose earlier
 *   link was unlinked may be linked again; that history stays visible.
 */
export function eligibleDocuments(
 documents: ApiDocument[],
 grant: ApiAccessGrant,
 links: ApiEvidenceLink[],
): ApiDocument[] {
 const activelyLinked = new Set(links.filter(l => l.active).map(l => l.documentId));
 return documents.filter(d =>
 d.processingStatus === 'Ready'
 && (d.vendorId === null || d.vendorId === grant.vendorId)
 && !activelyLinked.has(d.id));
}

/** User-facing message for any API failure (the backend's messages are accurate). */
export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}
