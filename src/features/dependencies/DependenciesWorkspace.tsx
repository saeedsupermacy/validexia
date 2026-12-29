// src/features/dependencies/DependenciesWorkspace.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { ArrowRight, Network } from 'lucide-react';
import { Button, EmptyState } from '../../shared/ui/core';
import { DataTable, DetailDrawer, FilterBar, MetadataList, MetricStrip, PageHeader, SectionHeading, StatusChip } from '../../shared/ui/ledger';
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

const selectCls = 'flex h-10 rounded-full border border-border bg-surface px-4 py-1 text-sm shadow-sm transition-colors hover:border-border-strong';

const ENTITY_LABEL: Record<ApiEntityType, string> = {
 arrangement: 'Arrangement',
 vendor: 'Vendor',
 internal_system: 'Internal system',
};

function statusChip(status: string) {
 if (status === 'Active' || status === 'Confirmed') return <StatusChip tone="low" label={status} />;
 if (status === 'Suspended' || status === 'Unverified') return <StatusChip tone="moderate" label={status} />;
 if (status === 'Revoked' || status === 'Rejected') return <StatusChip tone="critical" label={status} />;
 return <StatusChip tone="info" label={status} />;
}

function entityCell(type: ApiEntityType, id: string, name: string, onSelect: (type: ApiEntityType, id: string) => void) {
 return (
 <>
 <button
 type="button"
 className="font-medium text-text-primary underline-offset-2 hover:underline text-left"
 onClick={() => onSelect(type, id)}
 >
 {name}
 </button>
 <p className="mt-1 m-0"><span className="inline-flex rounded-full border border-border-subtle bg-interactive px-2 py-0.5 font-mono text-[11px] font-semibold text-text-secondary">{ENTITY_LABEL[type]}</span></p>
 </>
 );
}

function RelationshipTable({
 relationships,
 onSelect,
 caption,
 emptyMessage,
}: {
 relationships: ApiRelationship[];
 onSelect: (type: ApiEntityType, id: string) => void;
 caption: string;
 emptyMessage?: string;
}) {
 return (
 <DataTable
 caption={caption}
 rows={relationships}
 rowKey={relationship => `${relationship.type}-${relationship.id}`}
 emptyMessage={emptyMessage}
 columns={[
 {
 key: 'from',
 header: 'From',
 render: relationship => entityCell(relationship.sourceType, relationship.sourceId, relationship.sourceName, onSelect),
 },
 {
 key: 'to-arrow',
 header: '',
 render: () => <span className="inline-flex h-7 w-7 items-center justify-center rounded-full bg-[#c6f24e] text-[#10131f]"><ArrowRight aria-hidden="true" size={14} strokeWidth={2} /></span>,
 },
 {
 key: 'to',
 header: 'To',
 render: relationship => entityCell(relationship.targetType, relationship.targetId, relationship.targetName, onSelect),
 },
 {
 key: 'status',
 header: 'Status',
 render: relationship => (
 <div className="flex flex-wrap gap-1.5">
 {statusChip(relationship.status)}
 {relationship.verificationStatus && statusChip(relationship.verificationStatus)}
 {relationship.materiality && <StatusChip tone="info" label={relationship.materiality} />}
 </div>
 ),
 },
 {
 key: 'access',
 header: 'Access',
 render: relationship => (
 <span className="text-text-secondary">
 {relationship.type === 'vendor_system_access'
 ? `${relationship.privilegeLevel ?? '—'} · ${relationship.accessMethod ?? '—'}`
 : 'Register record'}
 </span>
 ),
 },
 {
 key: 'evidence',
 header: 'Evidence / source',
 render: relationship => (
 <>
 <span className="text-text-secondary">
 {relationship.type === 'vendor_system_access'
 ? relationship.evidenceDocumentIds.length > 0
 ? `${relationship.evidenceDocumentIds.length} evidence document(s)`
 : 'No evidence linked'
 : '—'}
 </span>
 <p className="text-xs text-text-tertiary mt-0.5 m-0">{relationship.provenance}</p>
 </>
 ),
 },
 ]}
 />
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
 <PageHeader
 reference="Program"
 title="Dependency Intelligence"
 description={`Which arrangements rely on which vendors, and which internal systems those vendors can reach — from recorded relationships only. Missing links are shown as missing, never filled in: no recorded grant does not mean no access, and an arrangement is never assigned its vendor's systems.${tenant ? ` Showing live data for ${tenant.tenantName}.` : ''}`}
 />

 {loading && overview === null && <TableSkeleton rows={5} cols={6} />}

 {!loading && loadError && overview === null && (
 <div className="vx-panel p-5" role="alert">
 <h2 className="text-sm font-semibold text-text-primary m-0">Dependency data could not be loaded</h2>
 <p className="text-sm text-text-secondary mt-1">{loadError}</p>
 <Button type="button" variant="outline" size="sm" className="mt-4" onClick={() => load(filters)}>
 Try again
 </Button>
 </div>
 )}

 {overview !== null && counts && (
 <>
 {loadError && (
 <div className="vx-panel vx-panel-warn p-5 mb-4" role="alert">
 <p className="text-sm text-text-secondary m-0">
 The latest refresh failed ({loadError}). Showing the last successfully loaded data — it may be stale.
 <Button type="button" variant="outline" size="sm" className="ml-3" onClick={() => load(filters)}>
 Retry
 </Button>
 </p>
 </div>
 )}

 <div className="mb-4">
 <MetricStrip
 ariaLabel="Dependency counts"
 items={[
 { label: 'Arrangements', value: counts.arrangements, detail: `${counts.materialArrangements} material` },
 { label: 'Vendors', value: counts.vendors },
 { label: 'Internal systems', value: counts.internalSystems },
 { label: 'Recorded access relationships', value: counts.recordedAccessRelationships },
 {
 label: 'Unverified grants',
 value: counts.unverifiedGrants,
 detail: `${counts.revokedGrants} revoked · ${counts.suspendedGrants} suspended`,
 },
 { label: 'Vendors with no recorded grant', value: counts.vendorsWithNoRecordedGrant },
 { label: 'Vendors on multiple systems', value: counts.vendorsOnMultipleSystems },
 ]}
 />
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
 <FilterBar
 chips={[
 ...(filters.status
 ? [{ label: `Status: ${filters.status}`, onRemove: () => applyFilters({ status: undefined }) }]
 : []),
 ...(filters.privilegeLevel
 ? [{ label: `Privilege: ${filters.privilegeLevel}`, onRemove: () => applyFilters({ privilegeLevel: undefined }) }]
 : []),
 ...(filters.accessMethod
 ? [{ label: `Access method: ${filters.accessMethod}`, onRemove: () => applyFilters({ accessMethod: undefined }) }]
 : []),
 ]}
 onClearAll={() => applyFilters({ status: undefined, privilegeLevel: undefined, accessMethod: undefined })}
 >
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
 </FilterBar>

 <RelationshipTable
 relationships={overview.relationships}
 onSelect={selectEntity}
 caption="Recorded dependency relationships"
 emptyMessage="No recorded relationships match the current filters. That is a statement about the records, not proof that no dependency exists."
 />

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

 <section className="mt-4">
 <SectionHeading title="What this view cannot tell you yet" />
 <div className="vx-ink p-6"><div aria-hidden="true" className="vx-ink-glow" />
 <p className="vx-kicker vx-kicker-lime relative m-0 mb-3">Known gaps · not filled in</p>
 <ul className="relative text-sm text-text-secondary m-0 pl-5 space-y-1.5">
 {overview.gaps.map(gap => (
 <li key={gap}>{gap}</li>
 ))}
 </ul>
 </div>
 </section>
 </>
 )}

 {detailError && (
 <div className="vx-panel vx-panel-warn p-5 mt-4" role="alert">
 <p className="text-sm text-text-secondary m-0">Detail could not be loaded: {detailError}</p>
 </div>
 )}

 {detail && (
 <DetailDrawer
 open
 title={`${ENTITY_LABEL[detail.entity.type]}: ${detail.entity.name}`}
 onClose={() => setDetail(null)}
 >
 <MetadataList
 items={[
 { term: 'Status', value: statusChip(detail.entity.status) },
 ...(detail.entity.detail ? [{ term: 'Detail', value: detail.entity.detail }] : []),
 ]}
 />
 <div className="mt-4">
 <RelationshipTable
 relationships={detail.relationships}
 onSelect={selectEntity}
 caption={`Recorded relationships for ${detail.entity.name}`}
 emptyMessage={`No relationships are recorded for this ${ENTITY_LABEL[detail.entity.type].toLowerCase()}. That means none are recorded — not that none exist.`}
 />
 </div>

 {detail.vendorAccessRelationships.length > 0 && (
 <>
 <h3 className="text-sm font-semibold text-text-primary mt-5 mb-2">
 Vendor&apos;s recorded access (not this arrangement&apos;s systems)
 </h3>
 <RelationshipTable
 relationships={detail.vendorAccessRelationships}
 onSelect={selectEntity}
 caption="Vendor's recorded access relationships"
 />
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

 <div className="vx-panel p-5 mt-4">
 <ul className="text-sm text-text-secondary m-0 pl-5">
 {detail.gaps.map(gap => (
 <li key={gap}>{gap}</li>
 ))}
 </ul>
 </div>
 </DetailDrawer>
 )}
 </>
 )}
 </div>
 );
}
