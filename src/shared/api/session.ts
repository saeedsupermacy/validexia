// src/shared/api/session.ts
import { api } from './client';

/**
 * Tenant context for the real backend.
 *
 * The backend authenticates with the bearer token the shared client already
 * sends, and selects the tenant per request via the X-Tenant-Id header —
 * membership is re-verified server-side on every call, so the header is a
 * selection, never a trust grant. GET /api/v1/session is the one endpoint
 * that works without a tenant header and tells us which tenants the signed-in
 * user actually belongs to; this module resolves that once and caches the
 * choice in localStorage (key read by shared/api/client.ts).
 */

export interface SessionMembership {
 tenantId: string;
 tenantName: string;
 role: string;
 status: string;
}

export interface SessionInfo {
 user: { id: string; subject: string };
 memberships: SessionMembership[];
 activeTenantId: string | null;
}

export interface TenantContext {
 tenantId: string;
 tenantName: string;
 role: string;
 userId: string;
}

const TENANT_KEY = 'validexia_tenant_id';

let cached: TenantContext | null = null;
let inflight: Promise<TenantContext> | null = null;

/** The signed-in user's session + own memberships (never auto-creates a tenant). */
export function fetchSession(signal?: AbortSignal): Promise<SessionInfo> {
 return api.get<SessionInfo>('/session', { signal, skipTenantHeader: true });
}

function remember(session: SessionInfo, chosen: SessionMembership): TenantContext {
 try { localStorage.setItem(TENANT_KEY, chosen.tenantId); } catch { /* storage unavailable */ }
 cached = {
 tenantId: chosen.tenantId,
 tenantName: chosen.tenantName,
 role: chosen.role,
 userId: session.user.id,
 };
 return cached;
}

/** Resolve (once per page load) the tenant the real-API modules should use. */
export function ensureTenantContext(signal?: AbortSignal): Promise<TenantContext> {
 if (cached) return Promise.resolve(cached);
 if (inflight) return inflight;
 inflight = (async () => {
 const session = await fetchSession(signal);
 // Only ACTIVE memberships can ever be selected: an invited/suspended
 // membership sent as X-Tenant-Id is denied server-side on every call.
 // Backend status values are lowercase ('active').
 const active = (session.memberships ?? []).filter(m => m.status === 'active');
 let stored: string | null = null;
 try { stored = localStorage.getItem(TENANT_KEY); } catch { /* storage unavailable */ }
 const chosen =
 active.find(m => m.tenantId === session.activeTenantId) ??
 active.find(m => m.tenantId === stored) ??
 active[0];
 if (!chosen) {
 throw { status: 403, code: 'NO_TENANT', message: 'Your account is not an active member of any workspace yet. Create your workspace from the header.' };
 }
 return remember(session, chosen);
 })();
 // A failed resolution must not poison later retries.
 inflight.catch(() => { inflight = null; });
 return inflight;
}

export interface BootstrapResult {
 tenantId: string;
 tenantName: string;
 role: string;
 status: string;
 created: boolean;
}

/**
 * Create the caller's one bootstrap workspace (M3.39) and hand the tenant
 * context over: the returned tenant becomes the stored selection, so the
 * next ensureTenantContext / X-Tenant-Id carries it. The server re-verifies
 * membership on every request regardless.
 */
export async function bootstrapTenant(name: string): Promise<BootstrapResult> {
 const result = await api.post<BootstrapResult>('/tenants/bootstrap', { name }, { skipTenantHeader: true });
 try { localStorage.setItem(TENANT_KEY, result.tenantId); } catch { /* storage unavailable */ }
 cached = null;
 inflight = null;
 return result;
}

/** Select one of the caller's own active tenants (server-validated + audited). */
export async function selectTenant(tenantId: string): Promise<void> {
 await api.post('/session/active-tenant', { tenantId }, { skipTenantHeader: true });
 try { localStorage.setItem(TENANT_KEY, tenantId); } catch { /* storage unavailable */ }
 cached = null;
 inflight = null;
}

/** The tenant resolved by ensureTenantContext, if it has run successfully. */
export function currentTenantContext(): TenantContext | null {
 return cached;
}
