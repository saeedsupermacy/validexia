// src/features/access-grants/AccessGrantsWorkspace.tsx
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Eye, KeyRound, Plus } from 'lucide-react';
import { Badge, Button, EmptyState } from '../../shared/ui/core';
import { DataTable, DetailDrawer, FilterBar, MetadataList, MetricStrip, PageHeader, SectionHeading, StatusChip } from '../../shared/ui/ledger';
import { HeatStrip, Panel } from '../../shared/ui/interiors';
import { Textarea } from '../../shared/ui/forms';
import { Dialog } from '../../shared/ui/Dialog';
import { TableSkeleton } from '../../shared/ui/loading';
import { showToast } from '../../shared/ui/toast';
import { clearNavParams, getNavParams } from '../../shared/navigation';
import type { TenantContext } from '../../shared/api/session';
import type { ApiVendor } from '../vendors/api';
import type { ApiInternalSystem } from '../internal-systems/api';
import {
 ACCESS_METHODS,
 LIFECYCLE_STATUSES,
 PRIVILEGE_LEVELS,
 SOURCE_KINDS,
 VERIFICATION_STATUSES,
 type ApiAccessGrant,
 type ApiAccessMethod,
 type ApiEvidenceLink,
 type ApiLifecycleStatus,
 type ApiPrivilegeLevel,
 type ApiSourceKind,
 type ApiVerificationStatus,
 type GrantFilters,
} from './api';
import type { ApiDocument } from '../documents/api';
import {
 apiErrorMessage,
 canModerate,
 confirmAccessGrant,
 createAccessGrant,
 eligibleDocuments,
 linkGrantEvidence,
 loadAccessGrants,
 loadGrantEvidence,
 loadReferenceData,
 loadTenantDocuments,
 recordDiscoveredGrant,
 reinstateAccessGrant,
 rejectAccessGrant,
 revokeAccessGrant,
 suspendAccessGrant,
 unlinkGrantEvidence,
 userLabel,
} from './service';
import { LatestRequestScope } from './latestRequest';

/**
 * Vendor Access Grants (M1 Slice 3B) — which vendor has access to which of
 * the tenant's internal systems, against the real backend
 * (/api/v1/access-grants). Verification and lifecycle are shown as the two
 * separate axes they are. There is no demo data and no local simulation:
 * the list is server-filtered, and every transition updates only from the
 * server's response. The detail dialog also carries the grant's evidence:
 * whole documents linked to the grant, with their link history.
 */

interface FilterState {
 vendorId: string;
 internalSystemId: string;
 lifecycleStatus: string;
 verificationStatus: string;
}

type TransitionKind = 'confirm' | 'reject' | 'suspend' | 'reinstate' | 'revoke';
type TransitionState = { kind: TransitionKind; grant: ApiAccessGrant };

const selectCls = 'flex h-10 rounded-full border border-border bg-surface px-4 py-1 text-sm shadow-sm transition-colors hover:border-border-strong';
const labelCls = 'block text-xs font-medium text-text-secondary mb-1.5';

function formatInstant(iso: string | null): string {
 if (!iso) return '—';
 const date = new Date(iso);
 return Number.isNaN(date.getTime()) ? '—' : date.toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });
}

function lifecycleBadge(status: ApiLifecycleStatus) {
 if (status === 'Active') return <StatusChip tone="low" label="Active" />;
 if (status === 'Suspended') return <StatusChip tone="moderate" label="Suspended" />;
 return <StatusChip tone="critical" label="Revoked" />;
}

function verificationBadge(status: ApiVerificationStatus) {
 if (status === 'Confirmed') return <StatusChip tone="low" label="Confirmed" />;
 if (status === 'Rejected') return <StatusChip tone="critical" label="Rejected" />;
 return <StatusChip tone="moderate" label="Unverified" />;
}

export function AccessGrantsWorkspace() {
 const [grants, setGrants] = useState<ApiAccessGrant[] | null>(null);
 const [vendors, setVendors] = useState<ApiVendor[]>([]);
 const [systems, setSystems] = useState<ApiInternalSystem[]>([]);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [loading, setLoading] = useState(true);
 const [loadError, setLoadError] = useState<string | null>(null);
 const [filters, setFilters] = useState<FilterState>(() => {
 const params = getNavParams();
 return {
 vendorId: typeof params.vendorId === 'string' ? params.vendorId : '',
 internalSystemId: typeof params.internalSystemId === 'string' ? params.internalSystemId : '',
 lifecycleStatus: '',
 verificationStatus: '',
 };
 });
 const [createOpen, setCreateOpen] = useState(false);
 const [detailId, setDetailId] = useState<string | null>(null);
 const [transition, setTransition] = useState<TransitionState | null>(null);

 const toApiFilters = useCallback((f: FilterState): GrantFilters => ({
 vendorId: f.vendorId || undefined,
 internalSystemId: f.internalSystemId || undefined,
 lifecycleStatus: (f.lifecycleStatus || undefined) as ApiLifecycleStatus | undefined,
 verificationStatus: (f.verificationStatus || undefined) as ApiVerificationStatus | undefined,
 }), []);

 // --- Grant-list loading: one owner of request ordering -----------------
 // A single effect (below) owns every grant-list request — the initial
 // load and every refilter — and the retry and the post-mutation refresh
 // go through the same loader. Each run begins a request on the scope,
 // which aborts the previous request and advances its generation; only
 // the latest request may write grants, tenant, loading or the list
 // error, so a slow earlier response can never overwrite newer results.
 const listScopeRef = useRef<LatestRequestScope | null>(null);
 if (listScopeRef.current === null) listScopeRef.current = new LatestRequestScope();
 const hasListRef = useRef(false);
 const [loadNonce, setLoadNonce] = useState(0);

 const runListLoad = useCallback(async () => {
 const scope = listScopeRef.current;
 if (!scope) return;
 const request = scope.begin();
 if (!hasListRef.current) setLoading(true);
 try {
 const result = await loadAccessGrants(toApiFilters(filters), request.signal);
 if (!request.isLatest()) return;
 hasListRef.current = true;
 setGrants(result.grants);
 setTenant(result.tenant);
 setLoadError(null);
 } catch (error) {
 if (request.isLatest()) setLoadError(apiErrorMessage(error));
 } finally {
 if (request.isLatest()) setLoading(false);
 }
 }, [filters, toApiFilters]);

 // The one grant-list effect: runs on mount — with the starting filters,
 // including any URL navigation parameters — and again whenever the
 // filters change or a retry is requested.
 useEffect(() => {
 runListLoad();
 }, [runListLoad, loadNonce]);

 // Abort any in-flight list request when the workspace unmounts.
 useEffect(() => () => listScopeRef.current?.abort(), []);

 // Navigation parameters are consumed by the initial filter state above;
 // clear them once on mount so a later visit starts unfiltered.
 useEffect(() => {
 clearNavParams();
 }, []);

 // Reference data (vendors + systems for the selectors and row names)
 // loads independently of the grant list — once on mount, and again when
 // a retry is requested. Its failure surfaces through the same load
 // error; the grant list itself is unaffected.
 useEffect(() => {
 const controller = new AbortController();
 (async () => {
 try {
 const reference = await loadReferenceData(controller.signal);
 if (controller.signal.aborted) return;
 setVendors(reference.vendors);
 setSystems(reference.systems);
 } catch (error) {
 if (!controller.signal.aborted) setLoadError(apiErrorMessage(error));
 }
 })();
 return () => controller.abort();
 }, [loadNonce]);

 const vendorName = useCallback(
 (id: string) => vendors.find(v => v.id === id)?.name ?? `Vendor ${id.slice(0, 8)}…`,
 [vendors]);
 const systemName = useCallback(
 (id: string) => systems.find(s => s.id === id)?.name ?? `System ${id.slice(0, 8)}…`,
 [systems]);

 const detail = grants?.find(g => g.id === detailId) ?? null;
 const hasFilters = Boolean(filters.vendorId || filters.internalSystemId || filters.lifecycleStatus || filters.verificationStatus);
 const moderate = canModerate(tenant);

 const afterMutation = useCallback(async (message: string) => {
 // Refresh through the same ordering scope as every other list load:
 // the refresh supersedes any in-flight request, and a newer refilter
 // supersedes it in turn. A failed refresh leaves the old list visible
 // and reports through the list error; the toast still confirms the
 // server's decision on the mutation itself.
 await runListLoad();
 showToast(message, 'success');
 }, [runListLoad]);

 return (
 <div>
 <PageHeader
 reference="Program"
 title="Access Grants"
 description={`Which vendors can access which of your internal systems, at what privilege, and whether that access has been verified.${tenant ? ` Showing live data for ${tenant.tenantName}.` : ''}`}
 actions={(
 <Button type="button" variant="primary" onClick={() => setCreateOpen(true)}>
 <Plus aria-hidden="true" size={16} strokeWidth={1.5} className="mr-1.5" /> Record grant
 </Button>
 )}
 />

 <div className="mb-4">
 <MetricStrip ariaLabel="Access grants summary" items={[
 { label: 'Grants shown', value: grants?.length ?? '—', detail: 'matching filters' },
 { label: 'Confirmed', value: (grants ?? []).filter(g => g.verificationStatus === 'Confirmed').length, detail: `of ${grants?.length ?? 0} shown`, tone: 'success' },
 { label: 'Unverified', value: (grants ?? []).filter(g => g.verificationStatus === 'Unverified').length, detail: `of ${grants?.length ?? 0} shown`, tone: (grants ?? []).some(g => g.verificationStatus === 'Unverified') ? 'warning' : 'default' },
 { label: 'Revoked', value: (grants ?? []).filter(g => g.lifecycleStatus === 'Revoked').length, detail: `of ${grants?.length ?? 0} shown`, tone: (grants ?? []).some(g => g.lifecycleStatus === 'Revoked') ? 'critical' : 'default' },
 ]} />
 </div>

 {grants !== null && grants.length > 0 && (
 <div className="mb-4">
 <Panel kicker="Verification" title="Grant verification strip" description="One cell per grant shown. Unverified access is shown as unverified — it is not proof of access, and not proof of its absence.">
 <HeatStrip
 ariaLabel={`Grant verification: ${grants.map(g => g.verificationStatus).join(', ')}`}
 cells={grants.map(g => ({
 label: g.lifecycleStatus === 'Revoked' ? 'Revoked' : g.verificationStatus,
 tone: g.lifecycleStatus === 'Revoked' ? 'bad' as const : g.verificationStatus === 'Confirmed' ? 'lime' as const : g.verificationStatus === 'Unverified' ? 'warn' as const : 'none' as const,
 title: `${vendorName(g.vendorId)} → ${systemName(g.internalSystemId)} — ${g.verificationStatus}, ${g.lifecycleStatus}`,
 }))}
 />
 </Panel>
 </div>
 )}

 <FilterBar
 chips={[
 ...(filters.vendorId ? [{ label: `Vendor: ${vendorName(filters.vendorId)}`, onRemove: () => setFilters(f => ({ ...f, vendorId: '' })) }] : []),
 ...(filters.internalSystemId ? [{ label: `Internal system: ${systemName(filters.internalSystemId)}`, onRemove: () => setFilters(f => ({ ...f, internalSystemId: '' })) }] : []),
 ...(filters.lifecycleStatus ? [{ label: `Lifecycle status: ${filters.lifecycleStatus}`, onRemove: () => setFilters(f => ({ ...f, lifecycleStatus: '' })) }] : []),
 ...(filters.verificationStatus ? [{ label: `Verification status: ${filters.verificationStatus}`, onRemove: () => setFilters(f => ({ ...f, verificationStatus: '' })) }] : []),
 ]}
 onClearAll={() => setFilters({ vendorId: '', internalSystemId: '', lifecycleStatus: '', verificationStatus: '' })}
 >
 <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-3 flex-1 min-w-[280px]">
 <div>
 <label htmlFor="filter-vendor" className={labelCls}>Vendor</label>
 <select id="filter-vendor" className={selectCls} value={filters.vendorId} onChange={e => setFilters(f => ({ ...f, vendorId: e.target.value }))}>
 <option value="">All vendors</option>
 {vendors.map(v => <option key={v.id} value={v.id}>{v.name}</option>)}
 </select>
 </div>
 <div>
 <label htmlFor="filter-system" className={labelCls}>Internal system</label>
 <select id="filter-system" className={selectCls} value={filters.internalSystemId} onChange={e => setFilters(f => ({ ...f, internalSystemId: e.target.value }))}>
 <option value="">All systems</option>
 {systems.map(s => <option key={s.id} value={s.id}>{s.name}</option>)}
 </select>
 </div>
 <div>
 <label htmlFor="filter-lifecycle" className={labelCls}>Lifecycle status</label>
 <select id="filter-lifecycle" className={selectCls} value={filters.lifecycleStatus} onChange={e => setFilters(f => ({ ...f, lifecycleStatus: e.target.value }))}>
 <option value="">All lifecycle states</option>
 {LIFECYCLE_STATUSES.map(s => <option key={s} value={s}>{s}</option>)}
 </select>
 </div>
 <div>
 <label htmlFor="filter-verification" className={labelCls}>Verification status</label>
 <select id="filter-verification" className={selectCls} value={filters.verificationStatus} onChange={e => setFilters(f => ({ ...f, verificationStatus: e.target.value }))}>
 <option value="">All verification states</option>
 {VERIFICATION_STATUSES.map(s => <option key={s} value={s}>{s}</option>)}
 </select>
 </div>
 </div>
 {hasFilters && (
 <span className="text-xs text-text-secondary">{grants?.length ?? 0} grant{(grants?.length ?? 0) === 1 ? '' : 's'} match these filters</span>
 )}
 </FilterBar>

 {loading && grants === null && <TableSkeleton rows={5} cols={6} />}

 {!loading && loadError && grants === null && (
 <section className="vx-panel p-5" role="alert">
 <h2 className="text-sm font-semibold text-text-primary m-0">Access grants could not be loaded</h2>
 <p className="text-sm text-text-secondary mt-1">{loadError}</p>
 <Button type="button" variant="outline" size="sm" className="mt-4" onClick={() => setLoadNonce(n => n + 1)}>
 Try again
 </Button>
 </section>
 )}

 {loadError && grants !== null && (
 <p role="alert" className="mb-4 text-sm text-risk-critical bg-risk-critical/10 border border-risk-critical/30 rounded-full px-3 py-2">
 The list could not be refreshed: {loadError}
 </p>
 )}

 {grants !== null && grants.length === 0 && !hasFilters && (
 <EmptyState
 icon={KeyRound}
 title="No access grants yet"
 description="Record the access a vendor holds into one of your internal systems, or log access you discovered during a review."
 whatItIs="Access grants are the record of vendor access into your own systems — the privilege, the method, where the record came from, and whether it has been verified."
 whyItsEmpty="No access grants have been recorded for this tenant yet. Nothing is pre-filled or imported."
 actionLabel="Record the first grant"
 onAction={() => setCreateOpen(true)}
 />
 )}

 {grants !== null && grants.length === 0 && hasFilters && (
 <section className="vx-panel p-5">
 <h2 className="text-sm font-semibold text-text-primary m-0">No grants match these filters</h2>
 <p className="text-sm text-text-secondary mt-1">Try a different combination, or clear the filters to see every grant.</p>
 <Button type="button" variant="outline" size="sm" className="mt-4" onClick={() => setFilters({ vendorId: '', internalSystemId: '', lifecycleStatus: '', verificationStatus: '' })}>
 Clear filters
 </Button>
 </section>
 )}

 {grants !== null && grants.length > 0 && (
 <DataTable
 caption="Access grants register"
 rows={grants}
 rowKey={grant => grant.id}
 columns={[
 {
 key: 'grant', header: 'Vendor → System',
 render: grant => (
 <>
 <button type="button" onClick={() => setDetailId(grant.id)} className="font-medium text-text-primary hover:underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-info rounded-sm text-left">
 {vendorName(grant.vendorId)} <span aria-hidden="true" className="text-text-tertiary">→</span> {systemName(grant.internalSystemId)}
 </button>
 <p className="text-xs text-text-secondary mt-0.5 m-0">
 Source: {grant.sourceKind}
 {grant.discoveryNote !== null && <> · <Badge className="ml-1">Discovered</Badge></>}
 </p>
 </>
 ),
 },
 { key: 'privilege', header: 'Privilege', render: grant => <span className="text-text-secondary">{grant.privilegeLevel}</span> },
 { key: 'method', header: 'Method', render: grant => <span className="text-text-secondary">{grant.accessMethod}</span> },
 { key: 'verification', header: 'Verification', render: grant => verificationBadge(grant.verificationStatus) },
 { key: 'lifecycle', header: 'Lifecycle', render: grant => lifecycleBadge(grant.lifecycleStatus) },
 { key: 'updated', header: 'Updated', render: grant => <span className="text-text-secondary whitespace-nowrap font-mono text-xs">{formatInstant(grant.updatedAt)}</span> },
 {
 key: 'actions', header: 'Actions',
 render: grant => (
 <div className="flex items-center justify-end">
 <Button type="button" variant="ghost" size="sm" onClick={() => setDetailId(grant.id)} aria-label={`View grant for ${vendorName(grant.vendorId)}`}>
 <Eye aria-hidden="true" size={16} strokeWidth={1.5} />
 </Button>
 </div>
 ),
 },
 ]}
 />
 )}

 {createOpen && (
 <GrantFormDialog
 vendors={vendors}
 systems={systems}
 onClose={() => setCreateOpen(false)}
 onSaved={async grant => {
 setCreateOpen(false);
 await afterMutation(
 grant.discoveryNote !== null
 ? 'Discovery recorded — the grant is Revoked and Unverified'
 : `Grant recorded for ${vendorName(grant.vendorId)}`);
 }}
 />
 )}

 {detail && (
 <GrantDetailDialog
 grant={detail}
 vendorName={vendorName(detail.vendorId)}
 systemName={systemName(detail.internalSystemId)}
 canModerate={moderate}
 onClose={() => setDetailId(null)}
 onTransition={kind => { setDetailId(null); setTransition({ kind, grant: detail }); }}
 />
 )}

 {transition && (
 <TransitionDialog
 state={transition}
 vendorName={vendorName(transition.grant.vendorId)}
 systemName={systemName(transition.grant.internalSystemId)}
 onClose={() => setTransition(null)}
 onDone={async message => {
 setTransition(null);
 await afterMutation(message);
 }}
 />
 )}
 </div>
 );
}

function GrantFormDialog({
 vendors,
 systems,
 onClose,
 onSaved,
}: {
 vendors: ApiVendor[];
 systems: ApiInternalSystem[];
 onClose: () => void;
 onSaved: (grant: ApiAccessGrant) => void;
}) {
 const [mode, setMode] = useState<'create' | 'discovery'>('create');
 const [vendorId, setVendorId] = useState('');
 const [internalSystemId, setInternalSystemId] = useState('');
 const [privilegeLevel, setPrivilegeLevel] = useState<ApiPrivilegeLevel>('Read');
 const [accessMethod, setAccessMethod] = useState<ApiAccessMethod>('Direct Login');
 const [sourceKind, setSourceKind] = useState<ApiSourceKind>('Customer Entered');
 const [discoveryNote, setDiscoveryNote] = useState('');
 const [formError, setFormError] = useState<string | null>(null);
 const [saving, setSaving] = useState(false);

 const submit = async () => {
 if (!vendorId) { setFormError('Choose the vendor this access belongs to'); return; }
 if (!internalSystemId) { setFormError('Choose the internal system being accessed'); return; }
 if (mode === 'discovery' && !discoveryNote.trim()) { setFormError('A discovery note is required — say where this access was found'); return; }
 setSaving(true);
 setFormError(null);
 try {
 const grant = mode === 'discovery'
 ? await recordDiscoveredGrant({ vendorId, internalSystemId, privilegeLevel, accessMethod, sourceKind, discoveryNote: discoveryNote.trim() })
 : await createAccessGrant({ vendorId, internalSystemId, privilegeLevel, accessMethod, sourceKind });
 onSaved(grant);
 } catch (error) {
 setFormError(apiErrorMessage(error));
 setSaving(false);
 }
 };

 return (
 <Dialog open onClose={onClose} title={mode === 'discovery' ? 'Record a discovered grant' : 'Record an access grant'} maxWidth="max-w-xl">
 <div className="p-6">
 <h2 className="text-base font-semibold text-text-primary m-0">
 {mode === 'discovery' ? 'Record a discovered grant' : 'Record an access grant'}
 </h2>

 <div className="mt-4 inline-flex items-center gap-1 p-1 bg-surface-hover/50 vx-inset" role="tablist" aria-label="Grant kind">
 <button type="button" role="tab" aria-selected={mode === 'create'} onClick={() => setMode('create')} className={`px-3 py-1.5 rounded-full text-xs font-medium transition-all focus:outline-none focus:ring-2 focus:ring-info ${mode === 'create' ? 'bg-surface text-text-primary ring-1 ring-border' : 'text-text-secondary hover:text-text-primary'}`}>
 New grant
 </button>
 <button type="button" role="tab" aria-selected={mode === 'discovery'} onClick={() => setMode('discovery')} className={`px-3 py-1.5 rounded-full text-xs font-medium transition-all focus:outline-none focus:ring-2 focus:ring-info ${mode === 'discovery' ? 'bg-surface text-text-primary ring-1 ring-border' : 'text-text-secondary hover:text-text-primary'}`}>
 Discovery
 </button>
 </div>

 {mode === 'discovery' ? (
 <p className="text-sm text-text-secondary mt-3 leading-relaxed">
 A discovered grant documents access you found during a review. It is recorded as
 <span className="font-medium text-text-primary"> Revoked and Unverified</span> — it never
 represents live access, and it cannot be confirmed into one. To authorize this access,
 record a new grant instead.
 </p>
 ) : (
 <p className="text-sm text-text-secondary mt-3">
 A new grant starts <span className="font-medium text-text-primary">Active and Unverified</span>.
 A tenant owner or admin can confirm or reject it afterwards.
 </p>
 )}

 <div className="mt-5 grid grid-cols-1 sm:grid-cols-2 gap-4">
 <div>
 <label htmlFor="grant-vendor" className={labelCls}>Vendor <span className="text-risk-critical">*</span></label>
 <select id="grant-vendor" className={selectCls} value={vendorId} onChange={e => setVendorId(e.target.value)}>
 <option value="">Choose a vendor…</option>
 {vendors.map(v => (
 <option key={v.id} value={v.id} disabled={v.status === 'Terminated'}>
 {v.name}{v.status === 'Terminated' ? ' (Terminated)' : ''}
 </option>
 ))}
 </select>
 </div>
 <div>
 <label htmlFor="grant-system" className={labelCls}>Internal system <span className="text-risk-critical">*</span></label>
 <select id="grant-system" className={selectCls} value={internalSystemId} onChange={e => setInternalSystemId(e.target.value)}>
 <option value="">Choose a system…</option>
 {systems.map(s => (
 <option key={s.id} value={s.id} disabled={s.status === 'Retired'}>
 {s.name}{s.status === 'Retired' ? ' (Retired)' : ''}
 </option>
 ))}
 </select>
 </div>
 <div>
 <label htmlFor="grant-privilege" className={labelCls}>Privilege level</label>
 <select id="grant-privilege" className={selectCls} value={privilegeLevel} onChange={e => setPrivilegeLevel(e.target.value as ApiPrivilegeLevel)}>
 {PRIVILEGE_LEVELS.map(p => <option key={p} value={p}>{p}</option>)}
 </select>
 </div>
 <div>
 <label htmlFor="grant-method" className={labelCls}>Access method</label>
 <select id="grant-method" className={selectCls} value={accessMethod} onChange={e => setAccessMethod(e.target.value as ApiAccessMethod)}>
 {ACCESS_METHODS.map(m => <option key={m} value={m}>{m}</option>)}
 </select>
 </div>
 <div className="sm:col-span-2">
 <label htmlFor="grant-source" className={labelCls}>Source of this record</label>
 <select id="grant-source" className={selectCls} value={sourceKind} onChange={e => setSourceKind(e.target.value as ApiSourceKind)}>
 {SOURCE_KINDS.map(s => <option key={s} value={s}>{s}</option>)}
 </select>
 </div>
 {mode === 'discovery' && (
 <div className="sm:col-span-2">
 <label htmlFor="grant-note" className={labelCls}>Discovery note <span className="text-risk-critical">*</span></label>
 <Textarea id="grant-note" value={discoveryNote} onChange={e => setDiscoveryNote(e.target.value)} placeholder="Where was this access found? e.g. Found in the Q3 access review export from the vendor" />
 </div>
 )}
 </div>

 {formError && (
 <p role="alert" className="mt-4 text-sm text-risk-critical bg-risk-critical/10 border border-risk-critical/30 rounded-full px-3 py-2">
 {formError}
 </p>
 )}

 <div className="mt-6 flex items-center justify-end gap-2">
 <Button type="button" variant="ghost" onClick={onClose} disabled={saving}>Cancel</Button>
 <Button type="button" variant="primary" onClick={submit} isLoading={saving}>
 {mode === 'discovery' ? 'Record discovery' : 'Record grant'}
 </Button>
 </div>
 </div>
 </Dialog>
 );
}

function GrantDetailDialog({
 grant,
 vendorName,
 systemName,
 canModerate: moderate,
 onClose,
 onTransition,
}: {
 grant: ApiAccessGrant;
 vendorName: string;
 systemName: string;
 canModerate: boolean;
 onClose: () => void;
 onTransition: (kind: TransitionKind) => void;
}) {
 const rows: Array<{ term: string; value: string }> = [
 { term: 'Vendor', value: vendorName },
 { term: 'Internal system', value: systemName },
 { term: 'Privilege level', value: grant.privilegeLevel },
 { term: 'Access method', value: grant.accessMethod },
 { term: 'Source of record', value: grant.sourceKind },
 { term: 'Recorded by', value: `${userLabel(grant.createdByUserId)} · ${formatInstant(grant.createdAt)}` },
 { term: 'Last updated', value: formatInstant(grant.updatedAt) },
 ];
 if (grant.verifiedByUserId || grant.verifiedAt) {
 rows.push({ term: 'Verified by', value: `${userLabel(grant.verifiedByUserId)} · ${formatInstant(grant.verifiedAt)}` });
 }
 if (grant.rejectionReason) rows.push({ term: 'Rejection reason', value: grant.rejectionReason });
 if (grant.discoveryNote) rows.push({ term: 'Discovery note', value: grant.discoveryNote });
 if (grant.suspendedAt) {
 rows.push({ term: 'Suspended', value: `${userLabel(grant.suspendedByUserId)} · ${formatInstant(grant.suspendedAt)}` });
 if (grant.suspensionReason) rows.push({ term: 'Suspension reason', value: grant.suspensionReason });
 }
 if (grant.reinstatedAt) {
 rows.push({ term: 'Reinstated', value: `${userLabel(grant.reinstatedByUserId)} · ${formatInstant(grant.reinstatedAt)}` });
 }
 if (grant.revokedAt) {
 rows.push({ term: 'Revoked', value: `${userLabel(grant.revokedByUserId)} · ${formatInstant(grant.revokedAt)}` });
 if (grant.revocationReason) rows.push({ term: 'Revocation reason', value: grant.revocationReason });
 }

 const isActive = grant.lifecycleStatus === 'Active';
 const isSuspended = grant.lifecycleStatus === 'Suspended';
 const isRevoked = grant.lifecycleStatus === 'Revoked';
 const canConfirm = isActive && (grant.verificationStatus === 'Unverified' || grant.verificationStatus === 'Rejected');
 const canReject = isActive && (grant.verificationStatus === 'Unverified' || grant.verificationStatus === 'Confirmed');

 return (
 <DetailDrawer open title={`${vendorName} → ${systemName}`} onClose={onClose}>
 <div className="flex items-center gap-2">
 {verificationBadge(grant.verificationStatus)}
 {lifecycleBadge(grant.lifecycleStatus)}
 </div>
 {grant.discoveryNote !== null && (
 <p className="mt-3 text-sm text-text-secondary leading-relaxed">
 This grant was recorded from a discovery. It is an assertion that access was found —
 not an authorization — and a revoked grant cannot be confirmed or reinstated. To
 authorize this access, record a new grant.
 </p>
 )}
 {isRevoked && grant.discoveryNote === null && (
 <p className="mt-3 text-sm text-text-secondary">Revocation is permanent. To restore this access, record a new grant.</p>
 )}

 <div className="mt-5">
 <MetadataList items={rows} />
 </div>

 <GrantEvidenceSection key={grant.id} grant={grant} vendorName={vendorName} />

 {!moderate && (canConfirm || canReject) && (
 <p className="mt-4 text-xs text-text-secondary">
 Confirming and rejecting grants is restricted to tenant owners and admins.
 </p>
 )}

 <div className="mt-6 flex flex-wrap items-center justify-end gap-2">
 <Button type="button" variant="ghost" onClick={onClose}>Close</Button>
 {canConfirm && (
 <Button type="button" variant="primary" disabled={!moderate} onClick={() => onTransition('confirm')}>
 Confirm access
 </Button>
 )}
 {canReject && (
 <Button type="button" variant="outline" disabled={!moderate} onClick={() => onTransition('reject')}>
 Reject
 </Button>
 )}
 {isActive && (
 <Button type="button" variant="outline" onClick={() => onTransition('suspend')}>
 Suspend
 </Button>
 )}
 {isSuspended && (
 <Button type="button" variant="primary" onClick={() => onTransition('reinstate')}>
 Reinstate
 </Button>
 )}
 {(isActive || isSuspended) && (
 <Button type="button" variant="danger" onClick={() => onTransition('revoke')}>
 Revoke
 </Button>
 )}
 </div>
 </DetailDrawer>
 );
}

/**
 * Evidence for one grant (Slice 3C): the whole documents linked to it,
 * against the real endpoints (GET/POST /access-grants/{id}/evidence,
 * POST .../evidence/{linkId}/unlink). Links are lifecycle records —
 * unlinked links stay visible as history, never deleted or hidden.
 * Evidence state is entirely local to this section: a failed evidence
 * request never touches the grant list, and loads are ordered through
 * LatestRequestScope so a stale response cannot overwrite newer state.
 * Eligibility filtering is presentation only; the server re-checks
 * every rule and its errors are shown as returned.
 */
function GrantEvidenceSection({ grant, vendorName }: { grant: ApiAccessGrant; vendorName: string }) {
 const [links, setLinks] = useState<ApiEvidenceLink[] | null>(null);
 const [evidenceError, setEvidenceError] = useState<string | null>(null);
 const [documents, setDocuments] = useState<ApiDocument[] | null>(null);
 const [documentsError, setDocumentsError] = useState<string | null>(null);
 const [evidenceNonce, setEvidenceNonce] = useState(0);
 const [documentsNonce, setDocumentsNonce] = useState(0);
 const [mode, setMode] = useState<'list' | 'link'>('list');
 const [selectedDocumentId, setSelectedDocumentId] = useState<string | null>(null);
 const [unlinkTarget, setUnlinkTarget] = useState<ApiEvidenceLink | null>(null);
 const [busy, setBusy] = useState<'link' | 'unlink' | null>(null);
 const [mutationError, setMutationError] = useState<string | null>(null);

 const evidenceScopeRef = useRef<LatestRequestScope | null>(null);
 if (evidenceScopeRef.current === null) evidenceScopeRef.current = new LatestRequestScope();
 const documentsScopeRef = useRef<LatestRequestScope | null>(null);
 if (documentsScopeRef.current === null) documentsScopeRef.current = new LatestRequestScope();

 const loadEvidence = useCallback(async () => {
 const scope = evidenceScopeRef.current;
 if (!scope) return;
 const request = scope.begin();
 try {
 const result = await loadGrantEvidence(grant.id, request.signal);
 if (!request.isLatest()) return;
 setLinks(result);
 setEvidenceError(null);
 } catch (error) {
 if (request.isLatest()) setEvidenceError(apiErrorMessage(error));
 }
 }, [grant.id]);

 const loadDocuments = useCallback(async () => {
 const scope = documentsScopeRef.current;
 if (!scope) return;
 const request = scope.begin();
 try {
 const result = await loadTenantDocuments(request.signal);
 if (!request.isLatest()) return;
 setDocuments(result);
 setDocumentsError(null);
 } catch (error) {
 if (request.isLatest()) setDocumentsError(apiErrorMessage(error));
 }
 }, []);

 useEffect(() => { loadEvidence(); }, [loadEvidence, evidenceNonce]);
 useEffect(() => { loadDocuments(); }, [loadDocuments, documentsNonce]);

 // Abort in-flight evidence/document requests when the dialog closes.
 useEffect(() => () => {
 evidenceScopeRef.current?.abort();
 documentsScopeRef.current?.abort();
 }, []);

 const documentById = useMemo(
 () => new Map((documents ?? []).map(d => [d.id, d])),
 [documents]);
 const documentName = useCallback(
 (id: string) => documentById.get(id)?.fileName ?? `Document ${id.slice(0, 8)}…`,
 [documentById]);
 const eligible = documents !== null && links !== null ? eligibleDocuments(documents, grant, links) : [];
 const selectedDocument = selectedDocumentId ? documentById.get(selectedDocumentId) ?? null : null;
 const activeCount = links?.filter(l => l.active).length ?? 0;

 const confirmLink = async () => {
 if (!selectedDocumentId || busy) return;
 setBusy('link');
 setMutationError(null);
 try {
 await linkGrantEvidence(grant.id, selectedDocumentId);
 showToast(`Evidence linked — ${documentName(selectedDocumentId)}`, 'success');
 setMode('list');
 setSelectedDocumentId(null);
 await loadEvidence();
 } catch (error) {
 // The server refused (not Ready, vendor mismatch, already linked):
 // show its message and change nothing — no simulated success.
 setMutationError(apiErrorMessage(error));
 } finally {
 setBusy(null);
 }
 };

 const confirmUnlink = async () => {
 if (!unlinkTarget || busy) return;
 setBusy('unlink');
 setMutationError(null);
 try {
 await unlinkGrantEvidence(grant.id, unlinkTarget.id);
 showToast(`Evidence unlinked — ${documentName(unlinkTarget.documentId)}`, 'success');
 setUnlinkTarget(null);
 await loadEvidence();
 } catch (error) {
 setMutationError(apiErrorMessage(error));
 } finally {
 setBusy(null);
 }
 };

 return (
 <div className="mt-6 border-t border-border-subtle pt-5">
 <SectionHeading
 title={links !== null ? `Evidence · ${activeCount} active${links.length > activeCount ? `, ${links.length - activeCount} unlinked` : ''}` : 'Evidence'}
 actions={mode === 'list' ? (
 <Button type="button" variant="outline" size="sm" disabled={links === null || busy !== null} onClick={() => { setMutationError(null); setUnlinkTarget(null); setMode('link'); }}>
 Link document
 </Button>
 ) : (
 <Button type="button" variant="ghost" size="sm" disabled={busy !== null} onClick={() => { setMode('list'); setSelectedDocumentId(null); setMutationError(null); }}>
 Back to evidence
 </Button>
 )}
 />

 {mode === 'list' && (
 <>
 {links === null && !evidenceError && (
 <p className="text-sm text-text-secondary mt-3">Loading evidence…</p>
 )}

 {evidenceError && (
 <div role="alert" className="mt-3 text-sm text-risk-critical bg-risk-critical/10 border border-risk-critical/30 rounded-full px-3 py-2">
 <p className="m-0">{links === null ? 'Evidence could not be loaded' : 'The evidence list could not be refreshed'}: {evidenceError}</p>
 <Button type="button" variant="outline" size="sm" className="mt-2" onClick={() => setEvidenceNonce(n => n + 1)}>
 Try again
 </Button>
 </div>
 )}

 {links !== null && links.length === 0 && !evidenceError && (
 <p className="text-sm text-text-secondary mt-3">
 No evidence documents are linked to this grant yet. Link a document that supports this access record.
 </p>
 )}

 {links !== null && links.length > 0 && (
 <ul className="mt-3 space-y-2.5 list-none p-0">
 {links.map(link => (
 <li key={link.id} className="flex items-start justify-between gap-3 border-b border-border-subtle py-2.5">
 <div className="min-w-0">
 <p className="text-sm font-medium text-text-primary m-0 truncate">{documentName(link.documentId)}</p>
 <p className="text-xs text-text-secondary mt-0.5 m-0">
 Linked by {userLabel(link.linkedByUserId)} · <span className="font-mono">{formatInstant(link.linkedAt)}</span>
 {link.active
 ? null
 : <> · Unlinked by {userLabel(link.unlinkedByUserId)} · <span className="font-mono">{formatInstant(link.unlinkedAt)}</span></>}
 </p>
 </div>
 <div className="flex items-center gap-2 shrink-0">
 {link.active
 ? <StatusChip tone="low" label="Active" />
 : <StatusChip tone="neutral" label="Unlinked" />}
 {link.active && (
 <Button type="button" variant="ghost" size="sm" disabled={busy !== null} onClick={() => { setMutationError(null); setUnlinkTarget(link); }}>
 Unlink
 </Button>
 )}
 </div>
 </li>
 ))}
 </ul>
 )}

 {unlinkTarget && (
 <div className="mt-3 vx-panel p-5">
 <p className="text-sm text-text-primary m-0">
 Unlink <span className="font-medium">{documentName(unlinkTarget.documentId)}</span> from this grant?
 </p>
 <p className="text-sm text-text-secondary mt-1 m-0">
 The link is not deleted — it stays in this list as an unlinked historical record.
 </p>
 {mutationError && (
 <p role="alert" className="mt-3 text-sm text-risk-critical bg-risk-critical/10 border border-risk-critical/30 rounded-full px-3 py-2">
 {mutationError}
 </p>
 )}
 <div className="mt-3 flex items-center justify-end gap-2">
 <Button type="button" variant="ghost" size="sm" onClick={() => setUnlinkTarget(null)} disabled={busy !== null}>Cancel</Button>
 <Button type="button" variant="danger" size="sm" onClick={confirmUnlink} isLoading={busy === 'unlink'} disabled={busy !== null}>
 Unlink document
 </Button>
 </div>
 </div>
 )}
 </>
 )}

 {mode === 'link' && (
 <>
 <p className="text-sm text-text-secondary mt-3 leading-relaxed">
 Only documents that finished processing (<span className="font-medium text-text-primary">Ready</span>) and are
 tenant-level or belong to <span className="font-medium text-text-primary">{vendorName}</span> can be linked,
 and a document already actively linked to this grant is not offered again. The server checks all of
 this again when you confirm.
 </p>

 {documents === null && !documentsError && (
 <p className="text-sm text-text-secondary mt-3">Loading documents…</p>
 )}

 {documentsError && (
 <div role="alert" className="mt-3 text-sm text-risk-critical bg-risk-critical/10 border border-risk-critical/30 rounded-full px-3 py-2">
 <p className="m-0">Documents could not be loaded: {documentsError}</p>
 <Button type="button" variant="outline" size="sm" className="mt-2" onClick={() => setDocumentsNonce(n => n + 1)}>
 Try again
 </Button>
 </div>
 )}

 {documents !== null && links === null && (
 <p className="text-sm text-text-secondary mt-3">Loading this grant's current links…</p>
 )}

 {documents !== null && links !== null && eligible.length === 0 && (
 <p className="text-sm text-text-secondary mt-3">
 No eligible documents. A document must be Ready, tenant-level or {vendorName}'s, and not already
 actively linked to this grant. Documents are added through the document upload workflow, which is
 separate from this screen.
 </p>
 )}

 {documents !== null && links !== null && eligible.length > 0 && (
 <ul className="mt-3 space-y-2 list-none p-0">
 {eligible.map(doc => (
 <li key={doc.id}>
 <button
 type="button"
 aria-pressed={selectedDocumentId === doc.id}
 disabled={busy !== null}
 onClick={() => setSelectedDocumentId(doc.id)}
 className={`w-full text-left border rounded-full px-3 py-2.5 transition-colors focus:outline-none focus:ring-2 focus:ring-info ${selectedDocumentId === doc.id ? 'border-info bg-info/10' : 'border-border-subtle hover:bg-surface-hover/50'}`}
 >
 <span className="block text-sm font-medium text-text-primary truncate">{doc.fileName}</span>
 <span className="block text-xs text-text-secondary mt-0.5">
 {doc.vendorId === null ? 'Tenant-level' : `Vendor: ${vendorName}`} · {doc.pageCount} page{doc.pageCount === 1 ? '' : 's'} · Ready
 </span>
 </button>
 </li>
 ))}
 </ul>
 )}

 {mutationError && (
 <p role="alert" className="mt-3 text-sm text-risk-critical bg-risk-critical/10 border border-risk-critical/30 rounded-full px-3 py-2">
 {mutationError}
 </p>
 )}

 <div className="mt-4 flex items-center justify-between gap-3">
 <p className="text-sm text-text-secondary m-0 truncate">
 {selectedDocument ? <>Link <span className="font-medium text-text-primary">{selectedDocument.fileName}</span> to this grant.</> : 'Choose a document above.'}
 </p>
 <Button type="button" variant="primary" size="sm" onClick={confirmLink} isLoading={busy === 'link'} disabled={!selectedDocumentId || busy !== null}>
 Link document
 </Button>
 </div>
 </>
 )}
 </div>
 );
}

const TRANSITION_COPY: Record<TransitionKind, { title: string; body: string; cta: string; done: string; needsReason: boolean; reasonLabel: string; danger?: boolean }> = {
 confirm: {
 title: 'Confirm this access?',
 body: 'Confirming records that a tenant owner or admin has verified this vendor access is legitimate. The grant stays Active.',
 cta: 'Confirm access',
 done: 'Access confirmed',
 needsReason: false,
 reasonLabel: '',
 },
 reject: {
 title: 'Reject this access?',
 body: 'Rejecting records that this access was reviewed and is not legitimate. The grant stays visible in every listing, marked Rejected.',
 cta: 'Reject access',
 done: 'Access rejected',
 needsReason: true,
 reasonLabel: 'Rejection reason',
 },
 suspend: {
 title: 'Suspend this access?',
 body: 'Suspension pauses the access without ending it. It can be reinstated later — unless the vendor is terminated in the meantime.',
 cta: 'Suspend access',
 done: 'Access suspended',
 needsReason: true,
 reasonLabel: 'Suspension reason',
 },
 reinstate: {
 title: 'Reinstate this access?',
 body: 'Reinstating returns a suspended grant to Active. If the vendor has been terminated, the reinstatement will be refused.',
 cta: 'Reinstate access',
 done: 'Access reinstated',
 needsReason: false,
 reasonLabel: '',
 },
 revoke: {
 title: 'Revoke this access permanently?',
 body: 'Revocation is terminal — it cannot be undone or reinstated. To restore this access afterwards, a new grant must be recorded.',
 cta: 'Revoke access',
 done: 'Access revoked',
 needsReason: true,
 reasonLabel: 'Revocation reason',
 danger: true,
 },
};

function TransitionDialog({
 state,
 vendorName,
 systemName,
 onClose,
 onDone,
}: {
 state: TransitionState;
 vendorName: string;
 systemName: string;
 onClose: () => void;
 onDone: (message: string) => void;
}) {
 const { kind, grant } = state;
 const copy = TRANSITION_COPY[kind];
 const [reason, setReason] = useState('');
 const [busy, setBusy] = useState(false);
 const [error, setError] = useState<string | null>(null);

 const run = async () => {
 if (copy.needsReason && !reason.trim()) {
 setError(`${copy.reasonLabel} is required`);
 return;
 }
 setBusy(true);
 setError(null);
 try {
 if (kind === 'confirm') await confirmAccessGrant(grant.id);
 else if (kind === 'reject') await rejectAccessGrant(grant.id, reason.trim());
 else if (kind === 'suspend') await suspendAccessGrant(grant.id, reason.trim());
 else if (kind === 'reinstate') await reinstateAccessGrant(grant.id);
 else await revokeAccessGrant(grant.id, reason.trim());
 onDone(`${copy.done} — ${vendorName} → ${systemName}`);
 } catch (e) {
 setError(apiErrorMessage(e));
 setBusy(false);
 }
 };

 return (
 <Dialog open onClose={onClose} title={copy.title} disableBackdropClose={busy}>
 <div className="p-6">
 <h2 className="text-base font-semibold text-text-primary m-0">{copy.title}</h2>
 <p className="text-sm text-text-secondary mt-1">
 {vendorName} <span aria-hidden="true" className="text-text-tertiary">→</span> {systemName} · {grant.privilegeLevel} · {grant.accessMethod}
 </p>
 <p className="text-sm text-text-secondary mt-2 leading-relaxed">{copy.body}</p>

 {copy.needsReason && (
 <div className="mt-4">
 <label htmlFor="transition-reason" className={labelCls}>{copy.reasonLabel} <span className="text-risk-critical">*</span></label>
 <Textarea id="transition-reason" value={reason} onChange={e => setReason(e.target.value)} placeholder="Required — recorded with the decision" />
 </div>
 )}

 {error && (
 <p role="alert" className="mt-4 text-sm text-risk-critical bg-risk-critical/10 border border-risk-critical/30 rounded-full px-3 py-2">
 {error}
 </p>
 )}

 <div className="mt-6 flex items-center justify-end gap-2">
 <Button type="button" variant="ghost" onClick={onClose} disabled={busy}>Cancel</Button>
 <Button type="button" variant={copy.danger ? 'danger' : 'primary'} onClick={run} isLoading={busy}>
 {copy.cta}
 </Button>
 </div>
 </div>
 </Dialog>
 );
}
