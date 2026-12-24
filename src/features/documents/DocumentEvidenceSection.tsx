// src/features/documents/DocumentEvidenceSection.tsx
import { useCallback, useEffect, useState } from 'react';
import { Download, Link2, Unlink } from 'lucide-react';
import { Button } from '../../shared/ui/core';
import { DataTable, SectionHeading, StatusChip } from '../../shared/ui/ledger';
import { showToast } from '../../shared/ui/toast';
import { navigateTo } from '../../shared/navigation';
import type { ApiDocument, DocumentTargetType } from './api';
import {
 TARGET_TYPE_LABELS,
 apiErrorMessage,
 downloadDocument,
 formatBytes,
 linkDocument,
 loadDocumentLinks,
 loadDocumentsForTarget,
 loadReadyDocuments,
 unlinkDocument,
} from './service';

/**
 * Shared "Document evidence" section for vendor / arrangement / assessment /
 * fourth-party detail views (M3.12). Lists documents linked as evidence to
 * this record through the shared documents API, and links/unlinks existing
 * Ready documents. It complements — never replaces — each module's own
 * evidence sections. Linking records evidence only; it never confirms or
 * approves this record. Files live in local development storage (see the
 * Documents workspace for the durability warning).
 */

interface LinkedDocument {
 document: ApiDocument;
 /** Null for a vendor document assigned at upload (legacy vendorId, no link row). */
 linkId: string | null;
}

const selectCls = 'flex h-9 rounded-md border border-border-strong bg-surface px-3 py-1 text-body transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';

export function DocumentEvidenceSection({
 targetType,
 targetId,
}: {
 targetType: DocumentTargetType;
 targetId: string;
}) {
 const [linked, setLinked] = useState<LinkedDocument[] | null>(null);
 const [available, setAvailable] = useState<ApiDocument[]>([]);
 const [selected, setSelected] = useState('');
 const [error, setError] = useState<string | null>(null);
 const [busy, setBusy] = useState(false);

 const fetchLinked = useCallback(async () => {
 const documents = await loadDocumentsForTarget(targetType, targetId);
 const withLinks = await Promise.all(
 documents.map(async document => {
 const links = await loadDocumentLinks(document.id);
 const link = links.find(
 candidate => candidate.targetType === targetType && candidate.targetId === targetId,
 );
 return { document, linkId: link?.id ?? null };
 }),
 );
 const ready = await loadReadyDocuments();
 const linkedIds = new Set(documents.map(document => document.id));
 const availableDocuments = ready.filter(document => !linkedIds.has(document.id));
 return { withLinks, availableDocuments };
 }, [targetType, targetId]);

 const load = useCallback(async () => {
 try {
 const { withLinks, availableDocuments } = await fetchLinked();
 setLinked(withLinks);
 setAvailable(availableDocuments);
 setError(null);
 } catch (loadError) {
 setError(apiErrorMessage(loadError));
 setLinked([]);
 }
 }, [fetchLinked]);

 useEffect(() => {
 let cancelled = false;
 fetchLinked()
 .then(({ withLinks, availableDocuments }) => {
 if (cancelled) return;
 setLinked(withLinks);
 setAvailable(availableDocuments);
 setError(null);
 })
 .catch(loadError => {
 if (cancelled) return;
 setError(apiErrorMessage(loadError));
 setLinked([]);
 });
 return () => {
 cancelled = true;
 };
 }, [fetchLinked]);

 const act = async (work: () => Promise<void>, success: string) => {
 setBusy(true);
 setError(null);
 try {
 await work();
 await load();
 showToast(success, 'success');
 } catch (actError) {
 setError(apiErrorMessage(actError));
 } finally {
 setBusy(false);
 }
 };

 return (
 <section>
 <SectionHeading
 title="Document evidence"
 actions={(
 <Button type="button" variant="ghost" size="sm" onClick={() => navigateTo('documents')}>
 Open Documents
 </Button>
 )}
 />
 <div className="border border-border bg-surface rounded-md p-4">
 <p className="text-sm text-text-secondary m-0 mb-4">
 Documents linked as evidence for this {TARGET_TYPE_LABELS[targetType].toLowerCase()}.
 Linking records evidence only — it never confirms or approves this record. Files are kept
 in local development storage.
 </p>
 {error && <p className="text-sm text-risk-critical m-0 mb-4" role="alert">{error}</p>}
 {linked === null && <p className="text-sm text-text-secondary m-0">Loading document evidence…</p>}
 {linked !== null && linked.length === 0 && !error && (
 <p className="text-sm text-text-secondary m-0 mb-4">No documents linked yet.</p>
 )}
 {linked !== null && linked.length > 0 && (
 <div className="mb-4">
 <DataTable
 caption="Document evidence"
 rows={linked}
 rowKey={({ document }) => document.id}
 columns={[
 {
 key: 'document',
 header: 'Document',
 render: ({ document, linkId }) => (
 <span className="text-text-primary">
 {document.fileName}
 {linkId === null && (
 <span className="text-text-tertiary"> · assigned to this vendor at upload</span>
 )}
 </span>
 ),
 },
 { key: 'type', header: 'Type', render: ({ document }) => <span className="text-text-secondary">{document.fileType}</span> },
 { key: 'size', header: 'Size', numeric: true, render: ({ document }) => <span className="text-text-secondary">{formatBytes(document.fileSize)}</span> },
 {
 key: 'status',
 header: 'Status',
 render: ({ document }) => (
 <StatusChip
 tone={document.processingStatus === 'Ready' ? 'low' : 'moderate'}
 label={document.processingStatus}
 />
 ),
 },
 {
 key: 'actions',
 header: 'Actions',
 numeric: true,
 render: ({ document, linkId }) => (
 <span className="whitespace-nowrap">
 <Button
 type="button"
 variant="ghost"
 size="sm"
 disabled={busy}
 onClick={() =>
 void act(async () => downloadDocument(document), `Downloaded ${document.fileName}`)
 }
 >
 <Download aria-hidden="true" size={14} strokeWidth={1.5} className="mr-1.5" />
 Download
 </Button>
 {linkId !== null && (
 <Button
 type="button"
 variant="ghost"
 size="sm"
 disabled={busy}
 onClick={() =>
 void act(
 () => unlinkDocument(document.id, linkId),
 'Evidence link removed — the document is preserved',
 )
 }
 >
 <Unlink aria-hidden="true" size={14} strokeWidth={1.5} className="mr-1.5" />
 Unlink
 </Button>
 )}
 </span>
 ),
 },
 ]}
 />
 </div>
 )}
 <div className="flex flex-wrap items-end gap-3">
 <label className="flex flex-col gap-1 text-xs font-medium text-text-secondary">
 Link an existing document
 <select
 value={selected}
 onChange={event => setSelected(event.target.value)}
 className={selectCls}
 aria-label="Document to link"
 >
 <option value="">Choose a Ready document…</option>
 {available.map(document => (
 <option key={document.id} value={document.id}>
 {document.fileName} ({document.fileType})
 </option>
 ))}
 </select>
 </label>
 <Button
 type="button"
 variant="primary"
 size="sm"
 disabled={busy || !selected}
 isLoading={busy}
 onClick={() =>
 void act(async () => {
 await linkDocument(selected, targetType, targetId);
 setSelected('');
 }, 'Document linked as evidence')
 }
 >
 <Link2 aria-hidden="true" size={14} strokeWidth={1.5} className="mr-1.5" />
 Link as evidence
 </Button>
 </div>
 </div>
 </section>
 );
}
