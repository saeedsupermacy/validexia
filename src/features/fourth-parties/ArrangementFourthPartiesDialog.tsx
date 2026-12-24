// src/features/fourth-parties/ArrangementFourthPartiesDialog.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { Button } from '../../shared/ui/core';
import { StatusChip } from '../../shared/ui/ledger';
import { Dialog } from '../../shared/ui/Dialog';
import { showToast } from '../../shared/ui/toast';
import type { TenantContext } from '../../shared/api/session';
import {
 fourthPartiesApi,
 type ApiArrangementFourthParty,
 type ApiVendorFourthParty,
} from './api';
import { apiErrorMessage, loadArrangementAssociations, statusLabel } from './service';
import { ClaimActions } from './ClaimActions';
import { LatestRequestScope } from '../access-grants/latestRequest';

/**
 * Arrangement fourth-party associations (M3.7): which of the vendor's
 * fourth-party relationships are relevant to this arrangement, as their
 * own independently confirmed claims. The arrangement's recorded
 * materiality is shown as-is; confirming the vendor relationship never
 * confirms an association.
 */

const inputCls =
 'flex h-8 w-full rounded border border-border-strong bg-surface px-3 py-1 text-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';
const labelCls = 'block text-xs font-semibold text-text-secondary mb-1';

async function loadAllCandidates(vendorId: string) {
 const all: ApiVendorFourthParty[] = [];
 for (let offset = 0; ; offset += 500) {
 const page = await fourthPartiesApi.listRelationships({ vendorId, limit: 500, offset });
 all.push(...page);
 if (page.length < 500) break;
 }
 return all;
}

export function ArrangementFourthPartiesDialog({
 arrangementId,
 arrangementServiceName,
 arrangementMateriality,
 vendorId,
 onClose,
}: {
 arrangementId: string;
 arrangementServiceName: string;
 arrangementMateriality: string;
 vendorId: string;
 onClose: () => void;
}) {
 const [associations, setAssociations] = useState<ApiArrangementFourthParty[] | null>(null);
 const [relationships, setRelationships] = useState<ApiVendorFourthParty[]>([]);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [selectedRelationship, setSelectedRelationship] = useState('');
 const [busy, setBusy] = useState(false);
 const [error, setError] = useState<string | null>(null);
 const [candidatesError, setCandidatesError] = useState<string | null>(null);
 const [candidatesLoaded, setCandidatesLoaded] = useState(false);
 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();

 const load = useCallback(async () => {
 const request = scopeRef.current!.begin();
 try {
 const [result, vendorRelationships] = await Promise.all([
 loadArrangementAssociations(arrangementId),
 loadAllCandidates(vendorId),
 ]);
 if (!request.isLatest()) return;
 setAssociations(result.associations);
 setTenant(result.tenant);
 setRelationships(
 vendorRelationships.filter(
 relationship => relationship.status !== 'REVOKED' &&
 relationship.status !== 'ENDED' &&
 relationship.fourthPartyStatus !== 'REVOKED' &&
 relationship.fourthPartyStatus !== 'ENDED',
 ),
 );
 setCandidatesLoaded(true);
 setCandidatesError(null);
 setError(null);
 } catch (loadError) {
 if (request.isLatest()) setError(apiErrorMessage(loadError));
 }
 }, [arrangementId, vendorId]);

 useEffect(() => {
 const request = scopeRef.current!.begin();
 loadArrangementAssociations(arrangementId, request.signal)
 .then(result => {
 if (!request.isLatest()) return;
 setAssociations(result.associations);
 setTenant(result.tenant);
 })
 .catch(loadError => {
 if (request.isLatest()) setError(apiErrorMessage(loadError));
 });
 loadAllCandidates(vendorId)
 .then(vendorRelationships => {
 setRelationships(
 vendorRelationships.filter(
 relationship => relationship.status !== 'REVOKED' &&
 relationship.status !== 'ENDED' &&
 relationship.fourthPartyStatus !== 'REVOKED' &&
 relationship.fourthPartyStatus !== 'ENDED',
 ),
 );
 setCandidatesLoaded(true);
 })
 .catch(loadError => setCandidatesError(apiErrorMessage(loadError)));
 return () => scopeRef.current?.abort();
 }, [arrangementId, vendorId]);

 async function createAssociation() {
 if (!selectedRelationship) return;
 setBusy(true);
 setError(null);
 try {
 await fourthPartiesApi.createAssociation(selectedRelationship, arrangementId);
 setSelectedRelationship('');
 showToast('Association proposed — unverified until another owner/admin confirms', 'success');
 await load();
 } catch (createError) {
 setError(apiErrorMessage(createError));
 } finally {
 setBusy(false);
 }
 }

 return (
 <Dialog open onClose={onClose} title={`Fourth parties — ${arrangementServiceName}`} maxWidth="max-w-lg">
 <div className="p-6 space-y-4">
 <p className="text-xs text-text-secondary m-0">
 Recorded materiality: <span className="font-semibold text-text-primary">{arrangementMateriality}</span> (the firm&apos;s own
 determination, shown as recorded). Each association is confirmed independently of the vendor
 relationship.
 </p>
 {error && (
 <div role="alert" className="rounded-md border border-risk-critical/30 bg-risk-critical/10 px-3 py-2 text-sm text-risk-critical">
 {error}
 </div>
 )}
 {associations === null && !error && (
 <p className="text-xs text-text-tertiary m-0">Loading associations…</p>
 )}
 {associations !== null && associations.length === 0 && (
 <p className="text-xs text-text-tertiary m-0">
 No fourth-party association recorded for this arrangement.
 </p>
 )}
 {associations?.map(association => (
 <div key={association.id} className="rounded-md border border-border bg-surface p-3.5 space-y-2">
 <div className="flex flex-wrap items-center justify-between gap-2">
 <span className="text-sm font-semibold text-text-primary">{association.fourthPartyName}</span>
 <span className="flex flex-wrap gap-1.5">
 <StatusChip
 tone={association.status === 'CONFIRMED' ? 'low' : association.status === 'UNVERIFIED' ? 'moderate' : association.status === 'REVOKED' ? 'critical' : 'neutral'}
 label={statusLabel(association.status)}
 />
 <StatusChip
 tone={association.relationshipStatus === 'CONFIRMED' ? 'low' : association.relationshipStatus === 'UNVERIFIED' ? 'moderate' : association.relationshipStatus === 'REVOKED' ? 'critical' : 'neutral'}
 label={`relationship ${statusLabel(association.relationshipStatus)}`}
 />
 </span>
 </div>
 <ClaimActions
 kind="association"
 id={association.id}
 vendorId={association.vendorId}
 status={association.status}
 createdByUserId={association.createdByUserId}
 tenant={tenant}
 onChanged={() => void load()}
 />
 </div>
 ))}
 <div className="flex items-end gap-2">
 <div className="flex-1">
 <label className={labelCls} htmlFor="assoc-relationship">
 Associate a vendor fourth-party relationship
 </label>
 <select
 id="assoc-relationship"
 className={inputCls}
 value={selectedRelationship}
 onChange={event => setSelectedRelationship(event.target.value)}
 >
 <option value="">Select relationship…</option>
 {relationships.map(relationship => (
 <option key={relationship.id} value={relationship.id}>
 {relationship.fourthPartyName} ({statusLabel(relationship.status)})
 </option>
 ))}
 </select>
 </div>
 <Button
 variant="primary"
 size="sm"
 disabled={busy || !selectedRelationship}
 onClick={() => void createAssociation()}
 >
 {busy ? 'Saving…' : 'Propose'}
 </Button>
 </div>
 {candidatesError && (
 <div role="alert" className="rounded-md border border-risk-critical/30 bg-risk-critical/10 px-3 py-2 text-sm text-risk-critical">
 Candidate relationships could not be loaded ({candidatesError}). This does not mean the
 vendor has none.
 </div>
 )}
 {candidatesLoaded && !candidatesError && relationships.length === 0 && (
 <p className="text-xs text-text-tertiary m-0">
 This vendor has no live fourth-party relationship to associate yet — record one from the
 vendor record or the Fourth Parties workspace first.
 </p>
 )}
 <div className="flex justify-end">
 <Button variant="secondary" size="sm" onClick={onClose}>
 Close
 </Button>
 </div>
 </div>
 </Dialog>
 );
}
