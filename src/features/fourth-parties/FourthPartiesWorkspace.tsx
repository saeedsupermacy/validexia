// src/features/fourth-parties/FourthPartiesWorkspace.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { Network, Plus } from 'lucide-react';
import { Button, Card, CardContent, CardHeader, CardTitle, EmptyState, SectionLabel } from '../../shared/ui/core';
import { Dialog } from '../../shared/ui/Dialog';
import { TableSkeleton } from '../../shared/ui/loading';
import { showToast } from '../../shared/ui/toast';
import type { TenantContext } from '../../shared/api/session';
import { vendorsApi, type ApiVendor } from '../vendors/api';
import {
 fourthPartiesApi,
 type ApiFourthParty,
 type ApiFourthPartyDetail,
 type ApiFourthPartyOverview,
 type ApiPartyType,
 type ApiRelationshipType,
 type ApiSourceKind,
 type ApiVendorFourthParty,
} from './api';
import {
 PARTY_TYPE_LABELS,
 RELATIONSHIP_TYPE_LABELS,
 SOURCE_KIND_LABELS,
 apiErrorMessage,
 loadDetail,
 loadFourthParties,
 PAGE_SIZE,
 statusLabel,
} from './service';
import { ClaimActions } from './ClaimActions';
import { ConcentrationSection } from './ConcentrationSection';
import { TrajectoryEntityHistory, TrajectorySection } from './TrajectorySection';
import { LatestRequestScope } from '../access-grants/latestRequest';
import { DocumentEvidenceSection } from '../documents/DocumentEvidenceSection';
import { clearNavParams, getNavParams } from '../../shared/navigation';

/**
 * Fourth-Party Relationship Intelligence (M3.7) — real records from
 * /api/v1/fourth-parties, replacing the former demo workspace. Three
 * separate claims (entity, vendor relationship, arrangement association),
 * each born UNVERIFIED; confirmation is owner/admin-only and never by the
 * proposer. Legacy dependent-system names are shown as the unverified
 * gap they are, never as confirmed fourth parties. No demo data, no
 * fallback, no invented criticality or scores.
 */

const inputCls =
 'flex h-9 w-full rounded-md border border-border-strong bg-surface px-3 py-1 text-body shadow-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';
const labelCls = 'block text-xs font-semibold text-text-secondary mb-1';

const PARTY_TYPES = Object.keys(PARTY_TYPE_LABELS) as ApiPartyType[];
const RELATIONSHIP_TYPES = Object.keys(RELATIONSHIP_TYPE_LABELS) as ApiRelationshipType[];

function dash(value: string | null): string {
 return value && value.trim() ? value : '—';
}

export function FourthPartiesWorkspace() {
 const [overview, setOverview] = useState<ApiFourthPartyOverview | null>(null);
 const [entities, setEntities] = useState<ApiFourthParty[]>([]);
 const [relationships, setRelationships] = useState<ApiVendorFourthParty[]>([]);
 const [vendors, setVendors] = useState<ApiVendor[]>([]);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [loading, setLoading] = useState(true);
 const [loadError, setLoadError] = useState<string | null>(null);
 const [staleError, setStaleError] = useState<string | null>(null);
 const [statusFilter, setStatusFilter] = useState('all');
 // Vendor-scoped deep link (e.g. dependent-system click in vendor detail):
 // relationships load filtered to that vendor until the filter is cleared.
 const [vendorFilter, setVendorFilter] = useState<{ id: string | null; name: string | null }>(
 () => {
 const params = getNavParams();
 clearNavParams();
 return {
 id: typeof params.vendorId === 'string' ? params.vendorId : null,
 name: typeof params.vendorName === 'string' ? params.vendorName : null,
 };
 },
 );
 const vendorNameFilter = vendorFilter.name;
 const [entityOffset, setEntityOffset] = useState(0);
 const [relationshipOffset, setRelationshipOffset] = useState(0);
 const [detail, setDetail] = useState<ApiFourthPartyDetail | null>(null);
 const [detailError, setDetailError] = useState<string | null>(null);
 const [entityForm, setEntityForm] = useState<
 { mode: 'create' } | { mode: 'edit'; entity: ApiFourthParty } | null
 >(null);
 const [relationshipFormOpen, setRelationshipFormOpen] = useState(false);
 const [editingRelationship, setEditingRelationship] = useState<ApiVendorFourthParty | null>(null);
 const [hasLoaded, setHasLoaded] = useState(false);
 const hasLoadedRef = useRef(false);
 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();
 const detailIdRef = useRef<string | null>(null);

 const fetchScoped = useCallback(async (signal: AbortSignal) => {
 // A failed vendor lookup must not silently drop an active vendor
 // filter and load tenant-wide claims under the filter chip.
 const vendorList = vendorNameFilter || vendorFilter.id
 ? await vendorsApi.list(signal)
 : await vendorsApi.list(signal).catch(() => [] as ApiVendor[]);
 // Scope by vendor id when the deep link carries one; a name-only link
 // must match exactly one vendor or it is ambiguous and fails honestly
 // instead of loading a same-named vendor's claims.
 let scopedVendor: ApiVendor | undefined;
 if (vendorFilter.id) {
 scopedVendor = vendorList.find(vendor => vendor.id === vendorFilter.id);
 if (!scopedVendor) throw new Error('The linked vendor was not found in this tenant.');
 } else if (vendorNameFilter) {
 const matches = vendorList.filter(vendor => vendor.name === vendorNameFilter);
 if (matches.length !== 1) {
 throw new Error(
 matches.length === 0
 ? 'The linked vendor was not found in this tenant.'
 : 'Multiple vendors share this name; open Fourth Parties from the vendor record instead.',
 );
 }
 scopedVendor = matches[0];
 }
 const result = await loadFourthParties(
 signal,
 entityOffset,
 relationshipOffset,
 statusFilter === 'all' ? undefined : statusFilter,
 scopedVendor?.id,
 );
 return { result, vendorList };
 }, [entityOffset, relationshipOffset, statusFilter, vendorFilter, vendorNameFilter]);

 const load = useCallback(async () => {
 const request = scopeRef.current!.begin();
 try {
 const { result, vendorList } = await fetchScoped(request.signal);
 if (!request.isLatest()) return;
 hasLoadedRef.current = true;
 setHasLoaded(true);
 setOverview(result.overview);
 setEntities(result.entities);
 setRelationships(result.relationships);
 setTenant(result.tenant);
 setVendors(vendorList);
 setLoadError(null);
 setStaleError(null);
 } catch (error) {
 if (!request.isLatest()) return;
 const message = apiErrorMessage(error);
 if (hasLoadedRef.current) setStaleError(message);
 else setLoadError(message);
 } finally {
 if (request.isLatest()) setLoading(false);
 }
 }, [fetchScoped]);

 useEffect(() => {
 const request = scopeRef.current!.begin();
 fetchScoped(request.signal)
 .then(({ result, vendorList }) => {
 if (!request.isLatest()) return;
 hasLoadedRef.current = true;
 setHasLoaded(true);
 setOverview(result.overview);
 setEntities(result.entities);
 setRelationships(result.relationships);
 setTenant(result.tenant);
 setVendors(vendorList);
 setLoadError(null);
 setStaleError(null);
 })
 .catch(error => {
 if (!request.isLatest()) return;
 if (hasLoadedRef.current) setStaleError(apiErrorMessage(error));
 else setLoadError(apiErrorMessage(error));
 })
 .finally(() => {
 if (request.isLatest()) setLoading(false);
 });
 return () => scopeRef.current?.abort();
 }, [fetchScoped]);

 const openDetail = useCallback(async (entityId: string) => {
 detailIdRef.current = entityId;
 setDetailError(null);
 try {
 const loaded = await loadDetail(entityId);
 if (detailIdRef.current === entityId) setDetail(loaded);
 } catch (error) {
 if (detailIdRef.current === entityId) setDetailError(apiErrorMessage(error));
 }
 }, []);

 const [concentrationRefresh, setConcentrationRefresh] = useState(0);
 const refresh = useCallback(async () => {
 setConcentrationRefresh(count => count + 1);
 await load();
 if (detailIdRef.current) await openDetail(detailIdRef.current);
 }, [load, openDetail]);

 const visibleRelationships = relationships;

 if (loading && !hasLoaded) {
 return (
 <div className="p-6">
 <TableSkeleton />
 </div>
 );
 }

 if (loadError && !hasLoaded) {
 return (
 <div className="p-6">
 <Card className="p-6" role="alert">
 <h2 className="text-base font-semibold text-text-primary m-0">Fourth parties could not be loaded</h2>
 <p className="text-sm text-text-secondary mt-2">{loadError}</p>
 <Button variant="primary" size="sm" onClick={() => void load()}>
 Retry
 </Button>
 </Card>
 </div>
 );
 }

 return (
 <div className="p-6 space-y-6">
 <div className="flex flex-wrap items-start justify-between gap-3">
 <div>
 <SectionLabel>Vendor Portfolio</SectionLabel>
 <h1 className="text-xl font-semibold text-text-primary m-0 mt-1">Fourth Parties</h1>
 <p className="text-sm text-text-secondary mt-1 max-w-2xl">
 Subcontractors and sub-processors behind your vendors, recorded as explicit claims. Every
 relationship starts unverified and is confirmed only by an owner/admin other than the person
 who proposed it.
 </p>
 </div>
 <div className="flex gap-2">
 <Button variant="secondary" size="sm" onClick={() => setEntityForm({ mode: 'create' })}>
 <Plus size={14} /> Fourth party
 </Button>
 <Button variant="primary" size="sm" onClick={() => setRelationshipFormOpen(true)}>
 <Plus size={14} /> Vendor relationship
 </Button>
 </div>
 </div>

 {staleError && (
 <Card className="p-4 border-status-warning" role="alert">
 <p className="text-sm text-text-secondary m-0">
 Refresh failed ({staleError}); showing the last loaded records.
 </p>
 </Card>
 )}

 {overview && (
 <div className="grid grid-cols-2 md:grid-cols-4 gap-4">
 {(
 [
 ['Fourth parties', overview.fourthParties],
 ['Relationships unverified', overview.relationshipsUnverified],
 ['Relationships confirmed', overview.relationshipsConfirmed],
 ['Associations confirmed', overview.associationsConfirmed],
 ['Evidence links', overview.evidenceLinks],
 ['Promotions', overview.promotions],
 ['Revoked / ended', overview.relationshipsRevoked + overview.relationshipsEnded],
 ['Unverified dependent-system names', overview.dependentSystemNames],
 ] as [string, number][]
 ).map(([label, value]) => (
 <Card key={label} className="p-4">
 <p className="text-xs font-semibold uppercase tracking-wider text-text-tertiary m-0">{label}</p>
 <p className="text-2xl font-semibold text-text-primary m-0 mt-1">{value}</p>
 </Card>
 ))}
 </div>
 )}

 {overview && overview.dependentSystemNames > 0 && (
 <Card className="p-4 border-status-warning">
 <p className="text-sm text-text-secondary m-0">
 {overview.dependentSystemNames} dependent-system name(s) are recorded on vendors. A name is
 an unverified dependent-system name — not a confirmed fourth-party record. Promote a name
 from the vendor record to create an unverified fourth-party claim for human confirmation.
 </p>
 </Card>
 )}

 <ConcentrationSection refreshKey={concentrationRefresh} />

 <TrajectorySection refreshKey={concentrationRefresh} />

 <Card>
 <CardHeader className="border-b border-border px-6 py-4">
 <CardTitle className="text-sm font-semibold uppercase tracking-wider">Fourth-party organizations</CardTitle>
 </CardHeader>
 <CardContent className="p-6 space-y-3">
 {entities.length === 0 && (
 <EmptyState
 icon={Network}
 title="No fourth parties recorded"
 description="Record a subcontractor or sub-processor organization, then link it to the vendors that use it."
 whatItIs="Fourth parties are the subcontractors and sub-processors behind your vendors."
 whyItsEmpty="No fourth-party organization has been recorded for this tenant yet."
 />
 )}
 {entities.map(entity => (
 <div key={entity.id} className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-border bg-surface p-3.5">
 <div>
 <p className="text-sm font-semibold text-text-primary m-0">{entity.name}</p>
 <p className="text-xs text-text-secondary m-0">
 {PARTY_TYPE_LABELS[entity.partyType] ?? entity.partyType}
 {' · '}{statusLabel(entity.status)}
 {entity.description ? ` · ${entity.description}` : ''}
 </p>
 </div>
 <div className="flex gap-2">
 <Button variant="secondary" size="sm" onClick={() => void openDetail(entity.id)}>
 Detail
 </Button>
 {entity.status !== 'REVOKED' && entity.status !== 'ENDED' && (
 <Button variant="secondary" size="sm" onClick={() => setEntityForm({ mode: 'edit', entity })}>
 Edit
 </Button>
 )}
 </div>
 <div className="w-full">
 <ClaimActions
 kind="entity"
 id={entity.id}
 vendorId=""
 status={entity.status}
 createdByUserId={entity.createdByUserId}
 tenant={tenant}
 onChanged={() => void refresh()}
 />
 </div>
 </div>
 ))}
 <div className="flex items-center justify-between pt-2">
 <Button variant="secondary" size="sm" disabled={entityOffset === 0} onClick={() => setEntityOffset(Math.max(0, entityOffset - PAGE_SIZE))}>
 Previous
 </Button>
 <span className="text-xs text-text-tertiary">
 {entities.length === 0 ? 0 : entityOffset + 1}–{entityOffset + entities.length}
 {overview ? ` of ${overview.fourthParties}` : ''}
 </span>
 <Button
 variant="secondary"
 size="sm"
 disabled={entities.length < PAGE_SIZE}
 onClick={() => setEntityOffset(entityOffset + PAGE_SIZE)}
 >
 Next
 </Button>
 </div>
 </CardContent>
 </Card>

 <Card>
 <CardHeader className="border-b border-border px-6 py-4 flex items-center justify-between">
 <CardTitle className="text-sm font-semibold uppercase tracking-wider">Vendor relationships</CardTitle>
 {vendorNameFilter && (
 <span className="text-xs text-text-secondary">
 Vendor = {vendorNameFilter}{' '}
 <button
 type="button"
 className="underline cursor-pointer bg-transparent border-0 p-0 text-xs text-text-secondary"
 onClick={() => { setVendorFilter({ id: null, name: null }); setRelationshipOffset(0); }}
 >
 clear
 </button>
 </span>
 )}
 <select
 aria-label="Filter by status"
 className={inputCls + ' w-44'}
 value={statusFilter}
 onChange={event => { setStatusFilter(event.target.value); setRelationshipOffset(0); }}
 >
 <option value="all">All statuses</option>
 <option value="UNVERIFIED">Unverified</option>
 <option value="CONFIRMED">Confirmed</option>
 <option value="REVOKED">Revoked</option>
 <option value="ENDED">Ended</option>
 </select>
 </CardHeader>
 <CardContent className="p-6 space-y-3">
 {visibleRelationships.length === 0 && (
 <p className="text-xs text-text-tertiary text-center py-4 m-0">
 No vendor relationships{statusFilter === 'all' ? ' recorded yet' : ' with this status'}.
 </p>
 )}
 {visibleRelationships.map(relationship => (
 <div key={relationship.id} className="rounded-lg border border-border bg-surface p-3.5 space-y-2">
 <div className="flex flex-wrap items-center justify-between gap-2">
 <p className="text-sm font-semibold text-text-primary m-0">
 {relationship.vendorName} → {relationship.fourthPartyName}
 </p>
 <span className="text-xs font-semibold text-text-secondary">
 {statusLabel(relationship.status)}
 </span>
 </div>
 <p className="text-xs text-text-secondary m-0">
 {RELATIONSHIP_TYPE_LABELS[relationship.relationshipType] ?? relationship.relationshipType}
 {' · '}Data: {dash(relationship.dataHandled)}
 {' · '}Residency: {dash(relationship.residency)}
 {' · '}Source: {SOURCE_KIND_LABELS[relationship.sourceKind] ?? relationship.sourceKind}
 </p>
 {relationship.verificationNote && (
 <p className="text-xs text-text-secondary m-0">
 Verification basis: {relationship.verificationNote}
 </p>
 )}
 {relationship.endReason && (
 <p className="text-xs text-text-secondary m-0">End reason: {relationship.endReason}</p>
 )}
 <div className="flex flex-wrap items-center gap-2">
 {relationship.status !== 'REVOKED' && relationship.status !== 'ENDED' && (
 <Button variant="secondary" size="sm" onClick={() => setEditingRelationship(relationship)}>
 Edit
 </Button>
 )}
 <ClaimActions
 kind="relationship"
 id={relationship.id}
 vendorId={relationship.vendorId}
 status={relationship.status}
 createdByUserId={relationship.createdByUserId}
 tenant={tenant}
 onChanged={() => void refresh()}
 />
 </div>
 </div>
 ))}
 <div className="flex items-center justify-between pt-2">
 <Button variant="secondary" size="sm" disabled={relationshipOffset === 0} onClick={() => setRelationshipOffset(Math.max(0, relationshipOffset - PAGE_SIZE))}>
 Previous
 </Button>
 <span className="text-xs text-text-tertiary">
 {relationships.length === 0 ? 0 : relationshipOffset + 1}–{relationshipOffset + relationships.length}
 </span>
 <Button
 variant="secondary"
 size="sm"
 disabled={relationships.length < PAGE_SIZE}
 onClick={() => setRelationshipOffset(relationshipOffset + PAGE_SIZE)}
 >
 Next
 </Button>
 </div>
 </CardContent>
 </Card>

 {detailError && (
 <Card className="p-4" role="alert">
 <p className="text-sm text-risk-critical m-0">{detailError}</p>
 </Card>
 )}

 {detail && (
 <Card>
 <CardHeader className="border-b border-border px-6 py-4 flex items-center justify-between">
 <CardTitle className="text-sm font-semibold uppercase tracking-wider">
 {detail.entity.name} — detail
 </CardTitle>
 <Button
 variant="secondary"
 size="sm"
 onClick={() => {
 detailIdRef.current = null;
 setDetail(null);
 }}
 >
 Close
 </Button>
 </CardHeader>
 <CardContent className="p-6 space-y-4">
 <p className="text-xs text-text-secondary m-0">
 {PARTY_TYPE_LABELS[detail.entity.partyType] ?? detail.entity.partyType}
 {detail.entity.description ? ` · ${detail.entity.description}` : ''}
 </p>
 <div>
 <h3 className="text-xs font-semibold uppercase tracking-wider text-text-tertiary">Vendor relationships</h3>
 {detail.relationships.length === 0 && (
 <p className="text-xs text-text-tertiary">No vendor relationship recorded for this fourth party.</p>
 )}
 {detail.relationships.map(relationship => (
 <p key={relationship.id} className="text-sm text-text-secondary m-0 py-1">
 {relationship.vendorName} — {statusLabel(relationship.status)} · Data:{' '}
 {dash(relationship.dataHandled)} · Residency: {dash(relationship.residency)} · Source:{' '}
 {SOURCE_KIND_LABELS[relationship.sourceKind] ?? relationship.sourceKind}
 </p>
 ))}
 </div>
 <div>
 <h3 className="text-xs font-semibold uppercase tracking-wider text-text-tertiary">
 Arrangement associations
 </h3>
 {detail.associations.length === 0 && (
 <p className="text-xs text-text-tertiary">
 No arrangement association recorded. Confirming a vendor relationship never creates one.
 </p>
 )}
 {detail.associations.map(association => (
 <div key={association.id} className="rounded-lg border border-border bg-surface p-3.5 space-y-2 mb-2">
 <p className="text-sm text-text-secondary m-0">
 {association.arrangementServiceName} ({association.arrangementMateriality}) —{' '}
 {statusLabel(association.status)}
 </p>
 <ClaimActions
 kind="association"
 id={association.id}
 vendorId={association.vendorId}
 status={association.status}
 createdByUserId={association.createdByUserId}
 tenant={tenant}
 onChanged={() => void refresh()}
 />
 </div>
 ))}
 </div>
 <TrajectoryEntityHistory fourthPartyId={detail.entity.id} />
 <div className="mt-4">
 <DocumentEvidenceSection targetType="FOURTH_PARTY" targetId={detail.entity.id} />
 </div>
 </CardContent>
 </Card>
 )}

 {entityForm && (
 <EntityFormDialog
 initial={entityForm.mode === 'edit' ? entityForm.entity : null}
 onClose={() => setEntityForm(null)}
 onSaved={() => {
 setEntityForm(null);
 void refresh();
 }}
 />
 )}
 {editingRelationship && (
 <RelationshipFormDialog
 vendors={vendors}
 entities={entities}
 editing={editingRelationship}
 onClose={() => setEditingRelationship(null)}
 onSaved={() => {
 setEditingRelationship(null);
 void refresh();
 }}
 />
 )}
 {relationshipFormOpen && (
 <RelationshipFormDialog
 vendors={vendors}
 entities={entities.filter(entity => entity.status !== 'REVOKED' && entity.status !== 'ENDED')}
 onClose={() => setRelationshipFormOpen(false)}
 onSaved={() => {
 setRelationshipFormOpen(false);
 void refresh();
 }}
 />
 )}
 </div>
 );
}

function EntityFormDialog({
 initial,
 onClose,
 onSaved,
}: {
 initial: ApiFourthParty | null;
 onClose: () => void;
 onSaved: () => void;
}) {
 const [name, setName] = useState(initial?.name ?? '');
 const [partyType, setPartyType] = useState<ApiPartyType>(initial?.partyType ?? 'SUBPROCESSOR');
 const [description, setDescription] = useState(initial?.description ?? '');
 const [busy, setBusy] = useState(false);
 const [error, setError] = useState<string | null>(null);

 async function save() {
 setBusy(true);
 setError(null);
 try {
 const payload = { name: name.trim(), partyType, description: description.trim() || null };
 if (initial) await fourthPartiesApi.update(initial.id, payload);
 else await fourthPartiesApi.create(payload);
 showToast(initial ? 'Fourth party updated' : 'Fourth party recorded', 'success');
 onSaved();
 } catch (saveError) {
 setError(apiErrorMessage(saveError));
 } finally {
 setBusy(false);
 }
 }

 return (
 <Dialog open onClose={onClose} title={initial ? 'Edit fourth party' : 'Record fourth party'} maxWidth="max-w-md">
 <div className="p-6 space-y-4">
 {initial && (
 <p className="text-xs text-text-secondary m-0">
 Changing the name or type returns confirmed vendor relationships to unverified for
 re-confirmation.
 </p>
 )}
 <div>
 <label className={labelCls} htmlFor="fp-name">Name</label>
 <input id="fp-name" className={inputCls} value={name} onChange={event => setName(event.target.value)} />
 </div>
 <div>
 <label className={labelCls} htmlFor="fp-type">Type</label>
 <select id="fp-type" className={inputCls} value={partyType} onChange={event => setPartyType(event.target.value as ApiPartyType)}>
 {PARTY_TYPES.map(type => (
 <option key={type} value={type}>{PARTY_TYPE_LABELS[type]}</option>
 ))}
 </select>
 </div>
 <div>
 <label className={labelCls} htmlFor="fp-description">
 Description{partyType === 'OTHER' ? ' (required for Other)' : ''}
 </label>
 <textarea id="fp-description" className={inputCls} rows={3} value={description} onChange={event => setDescription(event.target.value)} />
 </div>
 {error && (
 <div role="alert" className="rounded-lg border border-risk-critical/30 bg-risk-critical/10 px-3 py-2 text-sm text-risk-critical">
 {error}
 </div>
 )}
 <div className="flex justify-end gap-2">
 <Button variant="secondary" size="sm" onClick={onClose}>Cancel</Button>
 <Button
 variant="primary"
 size="sm"
 disabled={busy || !name.trim() || (partyType === 'OTHER' && !description.trim())}
 onClick={() => void save()}
 >
 {busy ? 'Saving…' : 'Save'}
 </Button>
 </div>
 </div>
 </Dialog>
 );
}

export function RelationshipFormDialog({
 vendors,
 entities,
 editing,
 onClose,
 onSaved,
}: {
 vendors: ApiVendor[];
 entities: ApiFourthParty[];
 editing?: ApiVendorFourthParty;
 onClose: () => void;
 onSaved: () => void;
}) {
 const [vendorId, setVendorId] = useState(editing?.vendorId ?? '');
 const [fourthPartyId, setFourthPartyId] = useState(editing?.fourthPartyId ?? '');
 const [relationshipType, setRelationshipType] = useState<ApiRelationshipType>(
 editing?.relationshipType ?? 'SUBCONTRACTOR',
 );
 const [explanation, setExplanation] = useState(editing?.relationshipExplanation ?? '');
 const [dataHandled, setDataHandled] = useState(editing?.dataHandled ?? '');
 const [residency, setResidency] = useState(editing?.residency ?? '');
 const [sourceKind, setSourceKind] = useState<ApiSourceKind>('CUSTOMER_ENTERED');
 const [busy, setBusy] = useState(false);
 const [error, setError] = useState<string | null>(null);

 async function save() {
 setBusy(true);
 setError(null);
 try {
 if (editing) {
 await fourthPartiesApi.updateRelationship(editing.id, {
 relationshipType,
 relationshipExplanation: explanation.trim() || null,
 dataHandled: dataHandled.trim() || null,
 residency: residency.trim() || null,
 });
 showToast(
 editing.status === 'CONFIRMED'
 ? 'Relationship updated — material changes return it to unverified for re-confirmation'
 : 'Relationship updated',
 'success',
 );
 onSaved();
 return;
 }
 await fourthPartiesApi.createRelationship({
 vendorId,
 fourthPartyId,
 relationshipType,
 relationshipExplanation: explanation.trim() || null,
 dataHandled: dataHandled.trim() || null,
 residency: residency.trim() || null,
 sourceKind,
 sourceReference: null,
 });
 showToast('Relationship proposed — unverified until another owner/admin confirms', 'success');
 onSaved();
 } catch (saveError) {
 setError(apiErrorMessage(saveError));
 } finally {
 setBusy(false);
 }
 }

 return (
 <Dialog open onClose={onClose} title={editing ? 'Edit vendor relationship' : 'Propose vendor relationship'} maxWidth="max-w-md">
 <div className="p-6 space-y-4">
 {!editing && (
 <>
 <div>
 <label className={labelCls} htmlFor="rel-vendor">Vendor</label>
 <select id="rel-vendor" className={inputCls} value={vendorId} onChange={event => setVendorId(event.target.value)}>
 <option value="">Select vendor…</option>
 {vendors.filter(vendor => vendor.status !== 'Terminated').map(vendor => (
 <option key={vendor.id} value={vendor.id}>{vendor.name}</option>
 ))}
 </select>
 </div>
 <div>
 <label className={labelCls} htmlFor="rel-fourth-party">Fourth party</label>
 <select id="rel-fourth-party" className={inputCls} value={fourthPartyId} onChange={event => setFourthPartyId(event.target.value)}>
 <option value="">Select fourth party…</option>
 {entities.map(entity => (
 <option key={entity.id} value={entity.id}>{entity.name}</option>
 ))}
 </select>
 </div>
 </>
 )}
 <div>
 <label className={labelCls} htmlFor="rel-type">Relationship type</label>
 <select id="rel-type" className={inputCls} value={relationshipType} onChange={event => setRelationshipType(event.target.value as ApiRelationshipType)}>
 {RELATIONSHIP_TYPES.map(type => (
 <option key={type} value={type}>{RELATIONSHIP_TYPE_LABELS[type]}</option>
 ))}
 </select>
 </div>
 {relationshipType === 'OTHER' && (
 <div>
 <label className={labelCls} htmlFor="rel-explanation">Explanation (required for Other)</label>
 <textarea id="rel-explanation" className={inputCls} rows={2} value={explanation} onChange={event => setExplanation(event.target.value)} />
 </div>
 )}
 <div className="grid grid-cols-2 gap-3">
 <div>
 <label className={labelCls} htmlFor="rel-data">Data handled</label>
 <input id="rel-data" className={inputCls} value={dataHandled} onChange={event => setDataHandled(event.target.value)} />
 </div>
 <div>
 <label className={labelCls} htmlFor="rel-residency">Residency</label>
 <input id="rel-residency" className={inputCls} value={residency} onChange={event => setResidency(event.target.value)} />
 </div>
 </div>
 {!editing && (
 <div>
 <label className={labelCls} htmlFor="rel-source">Source</label>
 <select id="rel-source" className={inputCls} value={sourceKind} onChange={event => setSourceKind(event.target.value as ApiSourceKind)}>
 <option value="CUSTOMER_ENTERED">Customer entered</option>
 <option value="VENDOR_PROVIDED">Vendor provided</option>
 </select>
 </div>
 )}
 {error && (
 <div role="alert" className="rounded-lg border border-risk-critical/30 bg-risk-critical/10 px-3 py-2 text-sm text-risk-critical">
 {error}
 </div>
 )}
 <div className="flex justify-end gap-2">
 <Button variant="secondary" size="sm" onClick={onClose}>Cancel</Button>
 <Button
 variant="primary"
 size="sm"
 disabled={busy || !vendorId || !fourthPartyId || (relationshipType === 'OTHER' && !explanation.trim())}
 onClick={() => void save()}
 >
 {busy ? 'Saving…' : editing ? 'Save changes' : 'Propose (unverified)'}
 </Button>
 </div>
 </div>
 </Dialog>
 );
}
