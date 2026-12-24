// src/features/fourth-parties/VendorFourthPartiesSection.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { Button } from '../../shared/ui/core';
import { DataTable, SectionHeading, StatusChip } from '../../shared/ui/ledger';
import { Dialog } from '../../shared/ui/Dialog';
import { showToast } from '../../shared/ui/toast';
import type { TenantContext } from '../../shared/api/session';
import { vendorsApi, type ApiDependentSystem } from '../vendors/api';
import {
 fourthPartiesApi,
 type ApiFourthParty,
 type ApiPartyType,
 type ApiRelationshipType,
 type ApiVendorFourthParty,
} from './api';
import {
 PARTY_TYPE_LABELS,
 RELATIONSHIP_TYPE_LABELS,
 SOURCE_KIND_LABELS,
 apiErrorMessage,
 loadVendorRelationships,
 statusLabel,
} from './service';
import { ClaimActions } from './ClaimActions';
import { RelationshipFormDialog } from './FourthPartiesWorkspace';
import { LatestRequestScope } from '../access-grants/latestRequest';

/**
 * Vendor-detail fourth-party section (M3.7): real vendor relationships
 * with confirm/revoke/end/evidence controls, plus legacy dependent-system
 * names kept visibly separate as unverified names with an explicit
 * Promote action. Promotion creates an unverified claim; the legacy name
 * is never modified or matched automatically.
 */

const inputCls =
 'flex h-8 w-full rounded border border-border-strong bg-surface px-3 py-1 text-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';
const labelCls = 'block text-xs font-semibold text-text-secondary mb-1';

export function VendorFourthPartiesSection({ vendorId }: { vendorId: string }) {
 const [relationships, setRelationships] = useState<ApiVendorFourthParty[] | null>(null);
 const [dependentSystems, setDependentSystems] = useState<ApiDependentSystem[]>([]);
 const [entities, setEntities] = useState<ApiFourthParty[]>([]);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [error, setError] = useState<string | null>(null);
 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();
 const [promoting, setPromoting] = useState<ApiDependentSystem | null>(null);
 const [editing, setEditing] = useState<ApiVendorFourthParty | null>(null);

 const load = useCallback(async () => {
 const request = scopeRef.current!.begin();
 try {
 const [result, systems, entityList] = await Promise.all([
 loadVendorRelationships(vendorId),
 vendorsApi.listDependentSystems(vendorId).catch(() => [] as ApiDependentSystem[]),
 fourthPartiesApi.list(undefined, 500, 0).catch(() => [] as ApiFourthParty[]),
 ]);
 if (!request.isLatest()) return;
 setRelationships(result.relationships);
 setTenant(result.tenant);
 setDependentSystems(systems);
 setEntities(entityList);
 setError(null);
 } catch (loadError) {
 if (request.isLatest()) setError(apiErrorMessage(loadError));
 }
 }, [vendorId]);

 useEffect(() => {
 const request = scopeRef.current!.begin();
 loadVendorRelationships(vendorId, request.signal)
 .then(result => {
 if (!request.isLatest()) return;
 setRelationships(result.relationships);
 setTenant(result.tenant);
 })
 .catch(loadError => {
 if (request.isLatest()) setError(apiErrorMessage(loadError));
 });
 vendorsApi.listDependentSystems(vendorId).then(setDependentSystems).catch(() => {});
 fourthPartiesApi.list(undefined, 500, 0).then(setEntities).catch(() => {});
 return () => scopeRef.current?.abort();
 }, [vendorId]);

 const promotedIds = new Set(
 (relationships ?? [])
 .filter(
 relationship =>
 relationship.status === 'UNVERIFIED' || relationship.status === 'CONFIRMED',
 )
 .map(relationship => relationship.sourceDependentSystemId)
 .filter((id): id is string => id !== null),
 );

 return (
 <section>
 <SectionHeading title="Fourth parties" />
 <div className="border border-border bg-surface rounded-md p-4 space-y-4">
 {error && (
 <div role="alert" className="rounded-md border border-risk-critical/30 bg-risk-critical/10 px-3 py-2 text-sm text-risk-critical">
 {error}
 </div>
 )}
 {relationships === null && !error && (
 <p className="text-xs text-text-tertiary m-0">Loading fourth-party relationships…</p>
 )}
 {relationships !== null && relationships.length === 0 && (
 <p className="text-xs text-text-tertiary m-0">
 No fourth-party relationship recorded for this vendor. That is a missing record, not proof
 that no subcontractor exists.
 </p>
 )}
 {relationships !== null && relationships.length > 0 && (
 <DataTable
 caption="Fourth-party relationships for this vendor"
 rows={relationships}
 rowKey={relationship => relationship.id}
 columns={[
 {
 key: 'fourth-party',
 header: 'Fourth party',
 render: relationship => (
 <>
 <span className="font-medium text-text-primary">{relationship.fourthPartyName}</span>
 <p className="text-xs text-text-secondary m-0 mt-0.5">
 {RELATIONSHIP_TYPE_LABELS[relationship.relationshipType] ?? relationship.relationshipType}
 {' · '}Data: {relationship.dataHandled ?? '—'}
 {' · '}Residency: {relationship.residency ?? '—'}
 {' · '}Source: {SOURCE_KIND_LABELS[relationship.sourceKind] ?? relationship.sourceKind}
 </p>
 </>
 ),
 },
 {
 key: 'status',
 header: 'Status',
 render: relationship => (
 <StatusChip
 tone={relationship.status === 'CONFIRMED' ? 'low' : relationship.status === 'UNVERIFIED' ? 'moderate' : relationship.status === 'REVOKED' ? 'critical' : 'neutral'}
 label={statusLabel(relationship.status)}
 />
 ),
 },
 {
 key: 'actions',
 header: 'Actions',
 render: relationship => (
 <div className="flex flex-wrap items-center gap-2">
 {relationship.status !== 'REVOKED' && relationship.status !== 'ENDED' && (
 <Button variant="secondary" size="sm" onClick={() => setEditing(relationship)}>
 Edit
 </Button>
 )}
 <ClaimActions
 kind="relationship"
 id={relationship.id}
 vendorId={vendorId}
 status={relationship.status}
 createdByUserId={relationship.createdByUserId}
 tenant={tenant}
 onChanged={() => void load()}
 />
 </div>
 ),
 },
 ]}
 />
 )}
 {dependentSystems.length > 0 && (
 <div className="space-y-2">
 <h3 className="text-sm font-semibold text-text-primary m-0">
 Unverified dependent-system names
 </h3>
 <p className="text-xs text-text-tertiary m-0">
 These names are not confirmed fourth-party records. Promote one to create an unverified
 claim for human confirmation; the name itself stays untouched.
 </p>
 {dependentSystems.map(system => (
 <div key={system.id} className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-dashed border-border bg-surface p-3">
 <span className="text-sm text-text-secondary">{system.name}</span>
 {promotedIds.has(system.id) ? (
 <StatusChip tone="info" label="Promoted" />
 ) : (
 <Button variant="secondary" size="sm" onClick={() => setPromoting(system)}>
 Promote
 </Button>
 )}
 </div>
 ))}
 </div>
 )}
 {editing && (
 <RelationshipFormDialog
 vendors={[]}
 entities={entities}
 editing={editing}
 onClose={() => setEditing(null)}
 onSaved={() => {
 setEditing(null);
 void load();
 }}
 />
 )}
 {promoting && (
 <PromoteDialog
 system={promoting}
 entities={entities.filter(entity => entity.status !== 'REVOKED' && entity.status !== 'ENDED')}
 onClose={() => setPromoting(null)}
 onSaved={() => {
 setPromoting(null);
 void load();
 }}
 />
 )}
 </div>
 </section>
 );
}

function PromoteDialog({
 system,
 entities,
 onClose,
 onSaved,
}: {
 system: ApiDependentSystem;
 entities: ApiFourthParty[];
 onClose: () => void;
 onSaved: () => void;
}) {
 const [name, setName] = useState(system.name);
 const [partyType, setPartyType] = useState<ApiPartyType>('SUBPROCESSOR');
 const [description, setDescription] = useState('');
 const [relationshipType, setRelationshipType] = useState<ApiRelationshipType>('SUBCONTRACTOR');
 const [explanation, setExplanation] = useState('');
 const [existingFourthPartyId, setExistingFourthPartyId] = useState('');
 const [busy, setBusy] = useState(false);
 const [error, setError] = useState<string | null>(null);

 async function save() {
 setBusy(true);
 setError(null);
 try {
 const promotion = await fourthPartiesApi.promote({
 dependentSystemId: system.id,
 name: name.trim(),
 partyType,
 description: description.trim() || null,
 relationshipType,
 relationshipExplanation: explanation.trim() || null,
 existingFourthPartyId: existingFourthPartyId || null,
 });
 showToast(
 promotion.created
 ? 'Promoted as an unverified fourth-party claim'
 : 'Already promoted — existing claim returned',
 'success',
 );
 onSaved();
 } catch (saveError) {
 setError(apiErrorMessage(saveError));
 } finally {
 setBusy(false);
 }
 }

 return (
 <Dialog open onClose={onClose} title="Promote dependent-system name" maxWidth="max-w-md">
 <div className="p-6 space-y-4">
 <p className="text-xs text-text-secondary m-0">
 This creates an unverified fourth-party relationship for human confirmation. The legacy
 name stays exactly as recorded; nothing is matched automatically.
 </p>
 <div>
 <label className={labelCls} htmlFor="promote-existing">Existing fourth party (optional)</label>
 <select
 id="promote-existing"
 className={inputCls}
 value={existingFourthPartyId}
 onChange={event => setExistingFourthPartyId(event.target.value)}
 >
 <option value="">Create a new fourth-party record</option>
 {entities.map(entity => (
 <option key={entity.id} value={entity.id}>{entity.name}</option>
 ))}
 </select>
 </div>
 {!existingFourthPartyId && (
 <>
 <div>
 <label className={labelCls} htmlFor="promote-name">Fourth-party name</label>
 <input id="promote-name" className={inputCls} value={name} onChange={event => setName(event.target.value)} />
 </div>
 <div>
 <label className={labelCls} htmlFor="promote-party-type">Type</label>
 <select id="promote-party-type" className={inputCls} value={partyType} onChange={event => setPartyType(event.target.value as ApiPartyType)}>
 {(Object.keys(PARTY_TYPE_LABELS) as ApiPartyType[]).map(type => (
 <option key={type} value={type}>{PARTY_TYPE_LABELS[type]}</option>
 ))}
 </select>
 </div>
 {partyType === 'OTHER' && (
 <div>
 <label className={labelCls} htmlFor="promote-description">Description (required for Other)</label>
 <textarea id="promote-description" className={inputCls} rows={2} value={description} onChange={event => setDescription(event.target.value)} />
 </div>
 )}
 </>
 )}
 <div>
 <label className={labelCls} htmlFor="promote-relationship-type">Relationship type</label>
 <select id="promote-relationship-type" className={inputCls} value={relationshipType} onChange={event => setRelationshipType(event.target.value as ApiRelationshipType)}>
 {(Object.keys(RELATIONSHIP_TYPE_LABELS) as ApiRelationshipType[]).map(type => (
 <option key={type} value={type}>{RELATIONSHIP_TYPE_LABELS[type]}</option>
 ))}
 </select>
 </div>
 {relationshipType === 'OTHER' && (
 <div>
 <label className={labelCls} htmlFor="promote-explanation">Explanation (required for Other)</label>
 <textarea id="promote-explanation" className={inputCls} rows={2} value={explanation} onChange={event => setExplanation(event.target.value)} />
 </div>
 )}
 {error && (
 <div role="alert" className="rounded-md border border-risk-critical/30 bg-risk-critical/10 px-3 py-2 text-sm text-risk-critical">
 {error}
 </div>
 )}
 <div className="flex justify-end gap-2">
 <Button variant="secondary" size="sm" onClick={onClose}>Cancel</Button>
 <Button
 variant="primary"
 size="sm"
 disabled={
 busy ||
 (!existingFourthPartyId && !name.trim()) ||
 (!existingFourthPartyId && partyType === 'OTHER' && !description.trim()) ||
 (relationshipType === 'OTHER' && !explanation.trim())
 }
 onClick={() => void save()}
 >
 {busy ? 'Saving…' : 'Promote (unverified)'}
 </Button>
 </div>
 </div>
 </Dialog>
 );
}
