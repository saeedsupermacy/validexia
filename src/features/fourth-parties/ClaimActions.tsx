// src/features/fourth-parties/ClaimActions.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { Button } from '../../shared/ui/core';
import { StatusChip } from '../../shared/ui/ledger';
import { Dialog } from '../../shared/ui/Dialog';
import { showToast } from '../../shared/ui/toast';
import type { TenantContext } from '../../shared/api/session';
import { documentsApi, type ApiDocument } from '../documents/api';
import {
 fourthPartiesApi,
 type ApiClaimStatus,
 type ApiEvidenceLink,
} from './api';
import { apiErrorMessage, canConfirm, confirmationBasis, isTerminal, parseEvidenceLinks } from './service';
import { LatestRequestScope } from '../access-grants/latestRequest';

/**
 * Confirm / revoke / end / evidence controls shared by vendor
 * relationships and arrangement associations. Confirmation is offered
 * only to an owner/admin who is not the proposer (the API enforces the
 * same rule); revoke/end require a reason; linking evidence never
 * confirms anything.
 */

const inputCls =
 'flex w-full rounded border border-border-strong bg-surface px-3 py-2 text-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';
const labelCls = 'block text-xs font-semibold text-text-secondary mb-1';

export interface ClaimActionsProps {
 kind: 'entity' | 'relationship' | 'association';
 id: string;
 vendorId: string;
 status: ApiClaimStatus;
 createdByUserId: string;
 tenant: TenantContext | null;
 onChanged: () => void;
}

export function ClaimActions({
 kind,
 id,
 vendorId,
 status,
 createdByUserId,
 tenant,
 onChanged,
}: ClaimActionsProps) {
 const [dialog, setDialog] = useState<'confirm' | 'revoke' | 'end' | null>(null);
 const [note, setNote] = useState('');
 const [busy, setBusy] = useState(false);
 const [error, setError] = useState<string | null>(null);
 const [evidenceOpen, setEvidenceOpen] = useState(false);
 const [evidence, setEvidence] = useState<ApiEvidenceLink[] | null>(null);
 const [documents, setDocuments] = useState<ApiDocument[]>([]);
 const [documentId, setDocumentId] = useState('');
 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();

 const loadEvidence = useCallback(async () => {
 const request = scopeRef.current!.begin();
 try {
 const raw =
 kind === 'relationship'
 ? await fourthPartiesApi.relationshipEvidence(id)
 : await fourthPartiesApi.associationEvidence(id);
 if (request.isLatest()) setEvidence(parseEvidenceLinks(raw));
 } catch (loadError) {
 if (request.isLatest()) setError(apiErrorMessage(loadError));
 }
 }, [id, kind]);

 useEffect(() => {
 if (evidenceOpen && evidence === null) {
 const request = scopeRef.current!.begin();
 const raw =
 kind === 'relationship'
 ? fourthPartiesApi.relationshipEvidence(id)
 : fourthPartiesApi.associationEvidence(id);
 raw
 .then(links => {
 if (request.isLatest()) setEvidence(parseEvidenceLinks(links));
 })
 .catch(loadError => {
 if (request.isLatest()) setError(apiErrorMessage(loadError));
 });
 documentsApi
 .list()
 .then(docs =>
 setDocuments(
 docs.filter(
 doc =>
 doc.processingStatus === 'Ready' &&
 (doc.vendorId === null || doc.vendorId === vendorId),
 ),
 ),
 )
 .catch(() => setDocuments([]));
 }
 }, [evidenceOpen, evidence, id, kind, vendorId]);

 const activeEvidence = evidence?.filter(link => link.active).length ?? null;

 async function submitDialog() {
 if (!dialog || !note.trim()) return;
 setBusy(true);
 setError(null);
 try {
 if (dialog === 'confirm') {
 if (kind === 'entity') await fourthPartiesApi.confirmEntity(id, note.trim());
 else if (kind === 'relationship') await fourthPartiesApi.confirmRelationship(id, note.trim());
 else await fourthPartiesApi.confirmAssociation(id, note.trim());
 showToast('Record confirmed', 'success');
 } else {
 if (kind === 'entity') await fourthPartiesApi.endEntity(id, dialog, note.trim());
 else if (kind === 'relationship') await fourthPartiesApi.endRelationship(id, dialog, note.trim());
 else await fourthPartiesApi.endAssociation(id, dialog, note.trim());
 showToast(dialog === 'revoke' ? 'Record revoked' : 'Record ended', 'success');
 }
 setDialog(null);
 setNote('');
 onChanged();
 } catch (submitError) {
 setError(apiErrorMessage(submitError));
 } finally {
 setBusy(false);
 }
 }

 async function linkEvidence() {
 if (!documentId) return;
 setBusy(true);
 setError(null);
 try {
 if (kind === 'relationship') await fourthPartiesApi.linkRelationshipEvidence(id, documentId);
 else await fourthPartiesApi.linkAssociationEvidence(id, documentId);
 setDocumentId('');
 await loadEvidence();
 showToast('Evidence linked (linking does not confirm the record)', 'success');
 } catch (linkError) {
 setError(apiErrorMessage(linkError));
 } finally {
 setBusy(false);
 }
 }

 async function unlinkEvidence(linkId: string) {
 setBusy(true);
 setError(null);
 try {
 if (kind === 'relationship') await fourthPartiesApi.unlinkRelationshipEvidence(id, linkId);
 else await fourthPartiesApi.unlinkAssociationEvidence(id, linkId);
 await loadEvidence();
 } catch (unlinkError) {
 setError(apiErrorMessage(unlinkError));
 } finally {
 setBusy(false);
 }
 }

 return (
 <div className="space-y-2">
 <div className="flex flex-wrap items-center gap-2">
 <StatusChip
 tone={status === 'CONFIRMED' ? 'low' : status === 'UNVERIFIED' ? 'moderate' : status === 'REVOKED' ? 'critical' : 'neutral'}
 label={confirmationBasis(status, activeEvidence)}
 />
 {canConfirm(tenant, createdByUserId, status) && (
 <Button variant="primary" size="sm" onClick={() => { setNote(''); setDialog('confirm'); }}>
 Confirm
 </Button>
 )}
 {status === 'UNVERIFIED' && tenant && tenant.userId === createdByUserId && (
 <span className="text-xs text-text-tertiary">
 Awaiting confirmation by another owner/admin — the proposer cannot confirm.
 </span>
 )}
 {!isTerminal(status) && (
 <>
 <Button variant="secondary" size="sm" onClick={() => { setNote(''); setDialog('revoke'); }}>
 Revoke
 </Button>
 <Button variant="secondary" size="sm" onClick={() => { setNote(''); setDialog('end'); }}>
 End
 </Button>
 </>
 )}
 {kind !== 'entity' && (
 <Button variant="secondary" size="sm" onClick={() => setEvidenceOpen(open => !open)}>
 Evidence{activeEvidence !== null ? ` (${activeEvidence})` : ''}
 </Button>
 )}
 </div>
 {error && (
 <div role="alert" className="rounded-md border border-risk-critical/30 bg-risk-critical/10 px-3 py-2 text-sm text-risk-critical">
 {error}
 </div>
 )}
 {evidenceOpen && (
 <div className="rounded-md border border-border bg-surface p-3 space-y-2">
 {evidence === null && <p className="text-xs text-text-tertiary m-0">Loading evidence…</p>}
 {evidence !== null && evidence.length === 0 && (
 <p className="text-xs text-text-tertiary m-0">
 No evidence linked. Confirmation rests on the verification note alone.
 </p>
 )}
 {evidence?.map(link => (
 <div key={link.id} className="flex items-center justify-between gap-2 text-xs">
 <span className="font-mono text-text-secondary">
 {documents.find(doc => doc.id === link.documentId)?.fileName ?? link.documentId}
 {link.active ? '' : ' (unlinked)'}
 </span>
 {link.active && (
 <Button variant="secondary" size="sm" disabled={busy} onClick={() => void unlinkEvidence(link.id)}>
 Unlink
 </Button>
 )}
 </div>
 ))}
 <div className="flex items-end gap-2">
 <div className="flex-1">
 <label className={labelCls} htmlFor={`evidence-doc-${id}`}>
 Link a Ready document
 </label>
 <select
 id={`evidence-doc-${id}`}
 className={inputCls}
 value={documentId}
 onChange={event => setDocumentId(event.target.value)}
 >
 <option value="">Select document…</option>
 {documents.map(doc => (
 <option key={doc.id} value={doc.id}>
 {doc.fileName}
 </option>
 ))}
 </select>
 </div>
 <Button variant="secondary" size="sm" disabled={busy || !documentId} onClick={() => void linkEvidence()}>
 Link
 </Button>
 </div>
 </div>
 )}
 <Dialog
 open={dialog !== null}
 onClose={() => { setDialog(null); setNote(''); }}
 title={dialog === 'confirm' ? 'Confirm record' : dialog === 'revoke' ? 'Revoke record' : 'End record'}
 maxWidth="max-w-md"
 >
 <div className="p-6 space-y-4">
 <p className="text-sm text-text-secondary m-0">
 {dialog === 'confirm'
 ? 'Confirmation records that you checked this claim. A verification note stating the basis is required; evidence is optional.'
 : 'This is terminal: the record is kept for history and cannot be confirmed afterwards. A reason is required.'}
 </p>
 <div>
 <label className={labelCls} htmlFor={`claim-note-${id}`}>
 {dialog === 'confirm' ? 'Verification note (required)' : 'Reason (required)'}
 </label>
 <textarea
 id={`claim-note-${id}`}
 className={inputCls}
 rows={3}
 value={note}
 onChange={event => setNote(event.target.value)}
 />
 </div>
 {error && (
 <div role="alert" className="rounded-md border border-risk-critical/30 bg-risk-critical/10 px-3 py-2 text-sm text-risk-critical">
 {error}
 </div>
 )}
 <div className="flex justify-end gap-2">
 <Button variant="secondary" size="sm" onClick={() => { setDialog(null); setNote(''); }}>
 Cancel
 </Button>
 <Button variant="primary" size="sm" disabled={busy || !note.trim()} onClick={() => void submitDialog()}>
 {busy ? 'Saving…' : dialog === 'confirm' ? 'Confirm' : dialog === 'revoke' ? 'Revoke' : 'End'}
 </Button>
 </div>
 </div>
 </Dialog>
 </div>
 );
}
