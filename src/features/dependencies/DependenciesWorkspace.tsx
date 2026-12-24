// src/features/dependencies/DependenciesWorkspace.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { ArrowRight, Network } from 'lucide-react';
import { Button, Card, EmptyState, SectionLabel, StatusBadge } from '../../shared/ui/core';
import { TableSkeleton } from '../../shared/ui/loading';
import type { TenantContext } from '../../shared/api/session';
import { LatestRequestScope } from '../access-grants/latestRequest';
import type {
 ApiDependencyDetail,
 ApiDependencyOverview,
 ApiEntityType,
 ApiRelationship,
 DependencyFilters,
} from './api';
import { apiErrorMessage, loadDetail, loadOverview } from './service';

/**
 * Vendor Dependency Intelligence (M3.6) — the tenant's recorded
 * arrangement -> vendor -> access grant -> internal system relationships,
 * from the real backend (/api/v1/dependencies).
 *
 * Only persisted relationships are shown. Arrangements are not directly
 * linked to internal systems in the recorded data, so an arrangement's
 * detail shows its vendor's access relationships separately, labelled as
 * the vendor's — never as the arrangement's systems. A vendor with no
 * recorded grant is reported as exactly that, not as having no access.
 * No risk score is computed or displayed. There is no demo data and no
 * local fallback: loading, empty and error states render honestly.
 */

const selectCls = 'flex h-9 w-full rounded-md border border-border-strong bg-surface px-3 py-1 text-body shadow-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';

const ENTITY_LABEL: Record<ApiEntityType, string> = {
 arrangement: 'Arrangement',
 vendor: 'Vendor',
 internal_system: 'Internal system',
};

function statusBadge(status: string) {
 if (status === 'Active' || status === 'Confirmed') return <StatusBadge status="success" label={status} />;
 if (status === 'Suspended' || status === 'Unverified') return <StatusBadge status="warning" label={status} />;
 if (status === 'Revoked' || status === 'Rejected') return <StatusBadge status="critical" label={status} />;
 return <StatusBadge status="info" label={status} />;
}

function RelationshipRow({
 relationship,
 onSelect,
}: {
 relationship: ApiRelationship;
 onSelect: (type: ApiEntityType, id: string) => void;
}) {
 const access = relationship.type === 'vendor_system_access';
 return (
 <tr className="border-b border-border-subtle last:border-0 hover:bg-surface-hover/50 transition-colors">
 <td className="px-5 py-3.5">
 <button
 type="button"
 className="font-medium text-text-primary underline-offset-2 hover:underline text-left"
 onClick={() => onSelect(relationship.sourceType, relationship.sourceId)}
 >
 {relationship.sourceName}
 </button>
 <p className="text-xs text-text-secondary mt-0.5 m-0">{ENTITY_LABEL[relationship.sourceType]}</p>
 </td>
 <td className="px-2 py-3.5 text-text-tertiary" aria-hidden="true">
 <ArrowRight size={14} strokeWidth={1.5} />
 </td>
 <td className="px-5 py-3.5">
 <button
 type="button"
 className="font-medium text-text-primary underline-offset-2 hover:underline text-left"
 onClick={() => onSelect(relationship.targetType, relationship.targetId)}
 >
 {relationship.targetName}
 </button>
 <p className="text-xs text-text-secondary mt-0.5 m-0">{ENTITY_LABEL[relationship.targetType]}</p>
 </td>
 <td className="px-5 py-3.5">
 <div className="flex flex-wrap gap-1.5">
 {statusBadge(relationship.status)}
 {relationship.verificationStatus && statusBadge(relationship.verificationStatus)}
 {relationship.materiality && <StatusBadge status="info" label={relationship.materiality} />}
 </div>
 </td>
 <td className="px-5 py-3.5 text-text-secondary">
 {access
 ? `${relationship.privilegeLevel ?? '—'} · ${relationship.accessMethod ?? '—'}`
 : 'Register record'}
 </td>
 <td className="px-5 py-3.5 text-text-secondary">
 {access
 ? relationship.evidenceDocumentIds.length > 0
 ? `${relationship.evidenceDocumentIds.length} evidence document(s)`
 : 'No evidence linked'
 : '—'}
 <p className="text-xs text-text-tertiary mt-0.5 m-0">{relationship.provenance}</p>
 </td>
 </tr>
 );
}

function RelationshipTable({
 relationships,
 onSelect,
}: {
 relationships: ApiRelationship[];
 onSelect: (type: ApiEntityType, id: string) => void;
}) {
 return (
 <Card>
 <div className="overflow-x-auto">
 <table className="w-full text-sm">
 <thead>
 <tr className="border-b border-border-subtle text-left">
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">From</th>
 <th scope="col" className="px-2 py-3"><span className="sr-only">to</span></th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">To</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Status</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Access</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Evidence / source</th>
 </tr>
 </thead>
 <tbody>
 {relationships.map(relationship => (
 <RelationshipRow
 key={`${relationship.type}-${relationship.id}`}
 relationship={relationship}
 onSelect={onSelect}
 />
 ))}
 </tbody>
 </table>
 </div>
 </Card>
 );
}

export function DependenciesWorkspace() {
 const [overview, setOverview] = useState<ApiDependencyOverview | null>(null);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [loading, setLoading] = useState(true);
 const [loadError, setLoadError] = useState<string | null>(null);
 const [filters, setFilters] = useState<DependencyFilters>({ limit: 100, offset: 0 });
 const [detail, setDetail] = useState<ApiDependencyDetail | null>(null);
 const [detailError, setDetailError] = useState<string | null>(null);
 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();
 const detailScopeRef = useRef<LatestRequestScope | null>(null);
 if (detailScopeRef.current === null) detailScopeRef.current = new LatestRequestScope();

 const load = useCallback(async (nextFilters: DependencyFilters) => {
 const request = scopeRef.current!.begin();
 setLoading(true);
 try {
 const result = await loadOverview(nextFilters, request.signal);
 if (!request.isLatest()) return;
 setOverview(result.overview);
 setTenant(result.tenant);
 setLoadError(null);
 } catch (error) {
 if (!request.isLatest()) return;
 setLoadError(apiErrorMessage(error));
 } finally {
 if (request.isLatest()) setLoading(false);
 }
 }, []);

 useEffect(() => {
 load({ limit: 100, offset: 0 });
 return () => scopeRef.current?.abort();
 }, [load]);

 const applyFilters = (patch: Partial<DependencyFilters>) => {
 const next = { ...filters, ...patch, offset: 0 };
 setFilters(next);
 load(next);
 };

 const selectEntity = useCallback(async (type: ApiEntityType, id: string) => {
 const request = detailScopeRef.current!.begin();
 setDetailError(null);
 try {
 const next = await loadDetail(type, id, request.signal);
 if (!request.isLatest()) return;
 setDetail(next);
 } catch (error) {
 if (!request.isLatest()) return;
 setDetail(null);
 setDetailError(apiErrorMessage(error));
 }
 }, []);

 const counts = overview?.counts;
 const empty = counts !== undefined
 && counts.arrangements === 0 && counts.vendors === 0 && counts.internalSystems === 0;

 return (
 <div>
 <div className="flex flex-wrap items-start justify-between gap-4 mb-6">
 <div>
 <SectionLabel>Program</SectionLabel>
 <h1 className="text-xl font-semibold text-text-primary tracking-tight m-0">Dependency Intelligence</h1>
 <p className="text-sm text-text-secondary mt-1 m-0 max-w-xl">
 Which arrangements rely on which vendors, and which internal systems those vendors can
 reach — from recorded relationships only. Missing links are shown as missing, never filled
 in: no recorded grant does not mean no access, and an arrangement is never assigned its
 vendor&apos;s systems.
 {tenant && <> Showing live data for <span className="font-medium text-text-primary">{tenant.tenantName}</span>.</>}
 </p>
 </div>
 </div>

 {loading && overview === null && <TableSkeleton rows={5} cols={6} />}

 {!loading && loadError && overview === null && (
 <Card className="p-6" role="alert">
 <h2 className="text-sm font-semibold text-text-primary m-0">Dependency data could not be loaded</h2>
 <p className="text-sm text-text-secondary mt-1">{loadError}</p>
 <Button type="button" variant="outline" size="sm" className="mt-4" onClick={() => load(filters)}>
 Try again
 </Button>
 </Card>
 )}

 {overview !== null && counts && (
 <>
 {loadError && (
 <Card className="p-4 mb-4 border-status-warning" role="alert">
 <p className="text-sm text-text-secondary m-0">
 The latest refresh failed ({loadError}). Showing the last successfully loaded data — it may be stale.
 <Button type="button" variant="outline" size="sm" className="ml-3" onClick={() => load(filters)}>
 Retry
 </Button>
 </p>
 </Card>
 )}

 <div className="flex flex-wrap items-center gap-x-5 gap-y-2 mb-4 text-sm text-text-secondary">
 <span><span className="font-semibold text-text-primary">{counts.arrangements}</span> arrangements ({counts.materialArrangements} material)</span>
 <span><span className="font-semibold text-text-primary">{counts.vendors}</span> vendors</span>
 <span><span className="font-semibold text-text-primary">{counts.internalSystems}</span> internal systems</span>
 <span><span className="font-semibold text-text-primary">{counts.recordedAccessRelationships}</span> recorded access relationships</span>
 <span>{counts.unverifiedGrants} unverified · {counts.revokedGrants} revoked · {counts.suspendedGrants} suspended</span>
 <span>{counts.vendorsWithNoRecordedGrant} vendor(s) with no recorded grant</span>
 <span>{counts.vendorsOnMultipleSystems} vendor(s) on multiple systems</span>
 </div>

 {empty ? (
 <EmptyState
 icon={Network}
 title="No dependency data recorded yet"
 description="Add vendors, arrangements, internal systems and access grants, and their recorded relationships will appear here."
 whatItIs="Dependency Intelligence connects the arrangements register, the vendor directory and access grants into one traceable view of who relies on whom."
 whyItsEmpty="No vendors, arrangements or internal systems have been created for this tenant yet. Nothing is pre-filled or imported."
 />
 ) : (
 <>
 <div className="flex flex-wrap gap-3 mb-4">
 <div className="w-48">
 <select
 className={selectCls}
 value={filters.status ?? ''}
 onChange={e => applyFilters({ status: e.target.value || undefined })}
 aria-label="Filter by status"
 >
 <option value="">All statuses</option>
 <option value="Active">Active</option>
 <option value="Suspended">Suspended</option>
 <option value="Revoked">Revoked</option>
 <option value="Ended">Ended</option>
 <option value="Unverified">Unverified</option>
 <option value="Confirmed">Confirmed</option>
 <option value="Rejected">Rejected</option>
 </select>
 </div>
 <div className="w-44">
 <select
 className={selectCls}
 value={filters.privilegeLevel ?? ''}
 onChange={e => applyFilters({ privilegeLevel: e.target.value || undefined })}
 aria-label="Filter by privilege level"
 >
 <option value="">All privileges</option>
 <option value="Read">Read</option>
 <option value="Write">Write</option>
 <option value="Admin">Admin</option>
 </select>
 </div>
 <div className="w-48">
 <select
 className={selectCls}
 value={filters.accessMethod ?? ''}
 onChange={e => applyFilters({ accessMethod: e.target.value || undefined })}
 aria-label="Filter by access method"
 >
 <option value="">All access methods</option>
 <option value="Direct Login">Direct Login</option>
 <option value="API">API</option>
 <option value="Network">Network</option>
 <option value="File Exchange">File Exchange</option>
 </select>
 </div>
 </div>

 {overview.relationships.length === 0 ? (
 <Card className="p-6">
 <p className="text-sm text-text-secondary m-0">
 No recorded relationships match the current filters. That is a statement about the
 records, not proof that no dependency exists.
 </p>
 </Card>
 ) : (
 <RelationshipTable relationships={overview.relationships} onSelect={selectEntity} />
 )}

 <div className="flex flex-wrap items-center gap-3 mt-4 text-sm text-text-secondary">
 <span>
 Showing {overview.relationships.length} of {overview.totalRelationships} recorded relationships
 </span>
 {overview.offset > 0 && (
 <Button
 type="button"
 variant="outline"
 size="sm"
 onClick={() => {
 const next = { ...filters, offset: Math.max(0, overview.offset - overview.limit) };
 setFilters(next);
 load(next);
 }}
 >
 Previous
 </Button>
 )}
 {overview.offset + overview.relationships.length < overview.totalRelationships && (
 <Button
 type="button"
 variant="outline"
 size="sm"
 onClick={() => {
 const next = { ...filters, offset: overview.offset + overview.limit };
 setFilters(next);
 load(next);
 }}
 >
 Next
 </Button>
 )}
 </div>

 <Card className="p-4 mt-4">
 <h2 className="text-sm font-semibold text-text-primary m-0">What this view cannot tell you yet</h2>
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {overview.gaps.map(gap => (
 <li key={gap}>{gap}</li>
 ))}
 </ul>
 </Card>
 </>
 )}

 {detailError && (
 <Card className="p-4 mt-4 border-status-warning" role="alert">
 <p className="text-sm text-text-secondary m-0">Detail could not be loaded: {detailError}</p>
 </Card>
 )}

 {detail && (
 <div className="mt-6">
 <div className="flex flex-wrap items-center gap-3 mb-3">
 <h2 className="text-base font-semibold text-text-primary m-0">
 {ENTITY_LABEL[detail.entity.type]}: {detail.entity.name}
 </h2>
 {statusBadge(detail.entity.status)}
 {detail.entity.detail && (
 <span className="text-sm text-text-secondary">{detail.entity.detail}</span>
 )}
 <Button type="button" variant="outline" size="sm" className="ml-auto" onClick={() => setDetail(null)}>
 Close detail
 </Button>
 </div>

 {detail.relationships.length > 0 ? (
 <RelationshipTable relationships={detail.relationships} onSelect={selectEntity} />
 ) : (
 <Card className="p-6">
 <p className="text-sm text-text-secondary m-0">
 No relationships are recorded for this {ENTITY_LABEL[detail.entity.type].toLowerCase()}.
 That means none are recorded — not that none exist.
 </p>
 </Card>
 )}

 {detail.vendorAccessRelationships.length > 0 && (
 <>
 <h3 className="text-sm font-semibold text-text-primary mt-5 mb-2">
 Vendor&apos;s recorded access (not this arrangement&apos;s systems)
 </h3>
 <RelationshipTable relationships={detail.vendorAccessRelationships} onSelect={selectEntity} />
 </>
 )}

 {detail.related.length > 0 && (
 <div className="flex flex-wrap gap-2 mt-4">
 {detail.related.map(entity => (
 <Button
 key={`${entity.type}-${entity.id}`}
 type="button"
 variant="outline"
 size="sm"
 onClick={() => selectEntity(entity.type, entity.id)}
 >
 {ENTITY_LABEL[entity.type]}: {entity.name}
 </Button>
 ))}
 </div>
 )}

 <Card className="p-4 mt-4">
 <ul className="text-sm text-text-secondary m-0 pl-5">
 {detail.gaps.map(gap => (
 <li key={gap}>{gap}</li>
 ))}
 </ul>
 </Card>
 </div>
 )}
 </>
 )}
 </div>
 );
}
