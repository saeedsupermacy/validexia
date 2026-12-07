// src/features/arrangements/service.ts
import { arrangementsApi, type ApiArrangement, type ApiMateriality, type ApiArrangementStatus, type ArrangementCreatePayload, type ArrangementUpdatePayload } from './api';
import { vendorsApi, type ApiVendor } from '../vendors/api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';

/**
 * Adapter seam between the Arrangements Register UI and the real backend.
 *
 * Like the internal-systems and assessments workspaces, the register has
 * no demo data and no fallback: the backend is the only source of truth, a
 * failed load surfaces as a retryable error state, and every server record
 * is validated field by field before the UI renders it — a malformed
 * record fails the load honestly instead of rendering as register data.
 * Vendor names come from the tenant's real vendor directory; a vendor the
 * directory no longer returns is shown by short id, never by an invented
 * name.
 */

export interface ArrangementsResult {
 arrangements: ApiArrangement[];
 vendors: ApiVendor[];
 tenant: TenantContext;
}

const MATERIALITIES: readonly string[] = ['Material', 'Not Material'];
const STATUSES: readonly string[] = ['Active', 'Ended'];

function requireString(value: unknown, field: string): string {
 if (typeof value !== 'string' || value.length === 0) {
 throw new Error(`arrangement record is missing a valid ${field}`);
 }
 return value;
}

function nullableString(value: unknown, field: string): string | null {
 if (value === null) return null;
 if (typeof value === 'string') return value;
 throw new Error(`arrangement record has an invalid ${field}`);
}

function nullableDate(value: unknown, field: string): string | null {
 const text = nullableString(value, field);
 if (text === null) return null;
 if (!/^\d{4}-\d{2}-\d{2}$/.test(text)) {
 throw new Error(`arrangement record has an invalid ${field}`);
 }
 return text;
}

/** Fail-closed validation of one server record against the API contract. */
export function parseArrangement(raw: unknown): ApiArrangement {
 if (raw === null || typeof raw !== 'object') {
 throw new Error('arrangement record is not an object');
 }
 const record = raw as Record<string, unknown>;
 const materiality = requireString(record.materiality, 'materiality');
 if (!MATERIALITIES.includes(materiality)) {
 throw new Error(`arrangement record has an unknown materiality: ${materiality}`);
 }
 const status = requireString(record.status, 'status');
 if (!STATUSES.includes(status)) {
 throw new Error(`arrangement record has an unknown status: ${status}`);
 }
 return {
 id: requireString(record.id, 'id'),
 vendorId: requireString(record.vendorId, 'vendorId'),
 serviceName: requireString(record.serviceName, 'serviceName'),
 businessFunction: nullableString(record.businessFunction, 'businessFunction'),
 description: nullableString(record.description, 'description'),
 materiality: materiality as ApiMateriality,
 materialityBasis: nullableString(record.materialityBasis, 'materialityBasis'),
 ownerUserId: nullableString(record.ownerUserId, 'ownerUserId'),
 status: status as ApiArrangementStatus,
 startDate: nullableDate(record.startDate, 'startDate'),
 endDate: nullableDate(record.endDate, 'endDate'),
 createdAt: requireString(record.createdAt, 'createdAt'),
 updatedAt: requireString(record.updatedAt, 'updatedAt'),
 };
}

/** Load the tenant's register and vendor directory from the real API. */
export async function loadArrangements(signal?: AbortSignal): Promise<ArrangementsResult> {
 const tenant = await ensureTenantContext(signal);
 const [rawArrangements, vendors] = await Promise.all([
 arrangementsApi.list(signal),
 vendorsApi.list(signal),
 ]);
 if (!Array.isArray(rawArrangements)) {
 throw new Error('arrangements response is not a list');
 }
 return { arrangements: rawArrangements.map(parseArrangement), vendors, tenant };
}

/** Create an arrangement on the real API; resolves with the parsed view. */
export async function createArrangement(payload: ArrangementCreatePayload): Promise<ApiArrangement> {
 await ensureTenantContext();
 return parseArrangement(await arrangementsApi.create(payload));
}

/** Full-replace update on the real API; resolves with the parsed view. */
export async function updateArrangement(id: string, payload: ArrangementUpdatePayload): Promise<ApiArrangement> {
 await ensureTenantContext();
 return parseArrangement(await arrangementsApi.update(id, payload));
}

/** Short, honest owner label for a user UUID — never an invented name. */
export function ownerLabel(ownerUserId: string | null): string {
 if (!ownerUserId) return 'Unassigned';
 return `Owner ${ownerUserId.slice(0, 8)}…`;
}

/** User-facing message for any API failure (the backend's messages are accurate). */
export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}
