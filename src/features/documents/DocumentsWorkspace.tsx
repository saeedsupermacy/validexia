// src/features/documents/DocumentsWorkspace.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { AlertTriangle, Download, FileText, Link2, Search, Unlink, Upload } from 'lucide-react';
import { Button, Card, CardContent, CardHeader, CardTitle, EmptyState, SectionLabel, StatusBadge } from '../../shared/ui/core';
import { Input } from '../../shared/ui/forms';
import { Dialog } from '../../shared/ui/Dialog';
import { showToast } from '../../shared/ui/toast';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { LatestRequestScope } from '../access-grants/latestRequest';
import { vendorsApi, type ApiVendor } from '../vendors/api';
import type {
 ApiDocument,
 ApiDocumentDetail,
 ApiStorageStatus,
 DocumentTargetType,
} from './api';
import {
 TARGET_TYPE_LABELS,
 apiErrorMessage,
 downloadDocument,
 formatBytes,
 formatInstant,
 linkDocument,
 loadDocumentDetail,
 loadDocuments,
 loadTargetOptions,
 unlinkDocument,
 uploadDocument,
 validateUploadFile,
 type TargetOption,
} from './service';

/**
 * Documents workspace (M3.12) — the tenant's real document register against
 * /api/v1/documents. Files live in LOCAL DEVELOPMENT STORAGE only: the
 * server's durability warning is shown persistently, uploads/downloads are
 * disabled when storage is unconfigured, and nothing here claims durable,
 * backed-up, or malware-scanned storage. No demo data: every row, link,
 * and target option comes from the tenant's real APIs, and mutations are
 * reflected only after the server confirms them. Linking a document as
 * evidence never confirms or approves the linked record.
 */

const PAGE_SIZE = 25;
const TARGET_TYPES: DocumentTargetType[] = ['VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY'];
const MEDIA_TYPES = ['', 'application/pdf', 'text/plain', 'text/markdown', 'text/csv'];

const selectCls = 'flex h-9 rounded-md border border-border-strong bg-surface px-3 py-1 text-body shadow-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';

function statusTone(status: string): 'success' | 'warning' | 'critical' | 'info' {
 if (status === 'Ready') return 'success';
 if (status === 'Failed') return 'critical';
 if (status === 'Processing') return 'warning';
 return 'info';
}

export function DocumentsWorkspace() {
 const [documents, setDocuments] = useState<ApiDocument[] | null>(null);
 const [total, setTotal] = useState(0);
 const [offset, setOffset] = useState(0);
 const [storage, setStorage] = useState<ApiStorageStatus | null>(null);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [loading, setLoading] = useState(true);
 const [loadError, setLoadError] = useState<string | null>(null);
 const [search, setSearch] = useState('');
 const [fileType, setFileType] = useState('');
 const [createdFrom, setCreatedFrom] = useState('');
 const [createdTo, setCreatedTo] = useState('');
 const [detail, setDetail] = useState<ApiDocumentDetail | null>(null);
 const [detailError, setDetailError] = useState<string | null>(null);
 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();

 const load = useCallback(async (nextOffset: number) => {
 const request = scopeRef.current!.begin();
 try {
 const result = await loadDocuments(
 {
 fileName: search.trim() || undefined,
 fileType: fileType || undefined,
 createdFrom: createdFrom || undefined,
 createdTo: createdTo || undefined,
 limit: PAGE_SIZE,
 offset: nextOffset,
 },
 request.signal,
 );
 if (!request.isLatest()) return;
 setDocuments(result.page.items);
 setTotal(result.page.total);
 setOffset(result.page.offset);
 setStorage(result.status);
 setTenant(result.tenant);
 setLoadError(null);
 } catch (error) {
 if (!request.isLatest()) return;
 setLoadError(apiErrorMessage(error));
 } finally {
 if (request.isLatest()) setLoading(false);
 }
 }, [search, fileType, createdFrom, createdTo]);

 // Event-handler reloads show the loading state; the effect load does not
 // set state synchronously.
 const reload = useCallback((nextOffset: number) => {
 setLoading(true);
 void load(nextOffset);
 }, [load]);

 useEffect(() => {
 load(0);
 return () => scopeRef.current?.abort();
 // Filters reload from the first page; `load` identity tracks them.
 }, [load]);

 const openDetail = useCallback(async (document: ApiDocument) => {
 setDetailError(null);
 try {
 setDetail(await loadDocumentDetail(document.id));
 } catch (error) {
 setDetailError(apiErrorMessage(error));
 }
 }, []);

 const refreshDetail = useCallback(async (documentId: string) => {
 setDetail(await loadDocumentDetail(documentId));
 }, []);

 const pageCount = Math.max(1, Math.ceil(total / PAGE_SIZE));
 const pageNumber = Math.floor(offset / PAGE_SIZE) + 1;

 return (
 <div>
 <div className="flex flex-wrap items-start justify-between gap-4 mb-6">
 <div>
 <SectionLabel>Evidence</SectionLabel>
 <h1 className="text-xl font-semibold text-text-primary tracking-tight m-0">Documents</h1>
 <p className="text-sm text-text-secondary mt-1 m-0 max-w-xl">
 Your tenant&apos;s document register: upload evidence files, download them, and link them
 to vendors, arrangements, assessments, and fourth parties. Linking records evidence only —
 it never confirms or approves the linked record.
 {tenant && <> Showing live data for <span className="font-medium text-text-primary">{tenant.tenantName}</span>.</>}
 </p>
 </div>
 </div>

 {storage && (
 <div className="flex gap-3 rounded-md border border-border bg-surface-hover/50 px-4 py-3 mb-6" role="note">
 <AlertTriangle aria-hidden="true" size={18} strokeWidth={1.5} className="text-text-secondary shrink-0 mt-0.5" />
 <div className="text-sm">
 <p className="font-semibold text-text-primary m-0">
 Local development storage{storage.configured ? '' : ' — not configured on this server'}
 </p>
 <p className="text-text-secondary m-0 mt-1">{storage.warning}</p>
 {!storage.configured && (
 <p className="text-text-secondary m-0 mt-1">
 Uploads and downloads are disabled until an operator configures storage. Document
 metadata and evidence links remain readable.
 </p>
 )}
 <p className="text-text-tertiary m-0 mt-1">
 Accepted: {storage.supportedExtensions.join(', ')} · up to {formatBytes(storage.maxFileSizeBytes)} per file.
 </p>
 </div>
 </div>
 )}

 <UploadPanel
 storage={storage}
 onUploaded={() => reload(0)}
 />

 <Card className="shadow-sm mt-6">
 <CardHeader className="border-b border-border px-6 py-4">
 <CardTitle className="text-sm font-semibold uppercase tracking-wider">
 Documents{total > 0 ? ` (${total})` : ''}
 </CardTitle>
 </CardHeader>
 <CardContent className="p-6">
 <div className="flex flex-wrap items-end gap-3 mb-4">
 <label className="flex flex-col gap-1 text-xs font-medium text-text-secondary">
 Search file name
 <span className="relative">
 <Search aria-hidden="true" size={14} strokeWidth={1.5} className="absolute left-2.5 top-1/2 -translate-y-1/2 text-text-tertiary" />
 <Input
 value={search}
 onChange={event => setSearch(event.target.value)}
 placeholder="e.g. soc2"
 className="pl-8"
 aria-label="Search file name"
 />
 </span>
 </label>
 <label className="flex flex-col gap-1 text-xs font-medium text-text-secondary">
 Type
 <select value={fileType} onChange={event => setFileType(event.target.value)} className={selectCls} aria-label="File type">
 {MEDIA_TYPES.map(type => (
 <option key={type || 'all'} value={type}>{type || 'All types'}</option>
 ))}
 </select>
 </label>
 <label className="flex flex-col gap-1 text-xs font-medium text-text-secondary">
 Uploaded from
 <Input type="date" value={createdFrom} onChange={event => setCreatedFrom(event.target.value)} aria-label="Uploaded from" />
 </label>
 <label className="flex flex-col gap-1 text-xs font-medium text-text-secondary">
 Uploaded to
 <Input type="date" value={createdTo} onChange={event => setCreatedTo(event.target.value)} aria-label="Uploaded to" />
 </label>
 </div>

 {loadError && (
 <div className="rounded-md border border-border px-4 py-3 mb-4" role="alert">
 <p className="text-sm font-semibold text-text-primary m-0">Documents could not be loaded</p>
 <p className="text-sm text-text-secondary m-0 mt-1">{loadError}</p>
 <Button type="button" variant="secondary" size="sm" className="mt-3" onClick={() => reload(offset)}>
 Retry
 </Button>
 </div>
 )}
 {detailError && (
 <p className="text-sm text-risk-critical m-0 mb-4" role="alert">{detailError}</p>
 )}

 {loading && documents === null && (
 <p className="text-sm text-text-secondary m-0">Loading documents…</p>
 )}
 {!loading && !loadError && documents !== null && documents.length === 0 && (
 <EmptyState
 icon={FileText}
 title="No documents yet"
 description="Upload a PDF, text, Markdown, or CSV evidence file to start the register. Files are kept in local development storage only."
 whatItIs="The tenant's evidence document register, with server checksums and links to vendors, arrangements, assessments, and fourth parties."
 whyItsEmpty="No documents match the current filters, or none have been uploaded yet."
 />
 )}
 {documents !== null && documents.length > 0 && (
 <>
 <div className="overflow-x-auto">
 <table className="w-full text-sm">
 <thead>
 <tr className="text-left text-xs uppercase tracking-wider text-text-tertiary border-b border-border">
 <th className="py-2 pr-4 font-semibold">File</th>
 <th className="py-2 pr-4 font-semibold">Type</th>
 <th className="py-2 pr-4 font-semibold">Size</th>
 <th className="py-2 pr-4 font-semibold">Status</th>
 <th className="py-2 pr-4 font-semibold">Uploaded</th>
 <th className="py-2 font-semibold"><span className="sr-only">Actions</span></th>
 </tr>
 </thead>
 <tbody>
 {documents.map(document => (
 <tr key={document.id} className="border-b border-border/60">
 <td className="py-2.5 pr-4">
 <span className="font-medium text-text-primary">{document.fileName}</span>
 {document.pageCount > 0 && (
 <span className="text-text-tertiary"> · {document.pageCount} pages</span>
 )}
 </td>
 <td className="py-2.5 pr-4 text-text-secondary">{document.fileType}</td>
 <td className="py-2.5 pr-4 text-text-secondary">{formatBytes(document.fileSize)}</td>
 <td className="py-2.5 pr-4">
 <StatusBadge status={statusTone(document.processingStatus)} label={document.processingStatus} />
 </td>
 <td className="py-2.5 pr-4 text-text-secondary">{formatInstant(document.createdAt)}</td>
 <td className="py-2.5 text-right whitespace-nowrap">
 <Button type="button" variant="secondary" size="sm" onClick={() => void openDetail(document)}>
 Detail
 </Button>{' '}
 <DownloadButton document={document} disabled={storage !== null && !storage.configured} />
 </td>
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 <div className="flex items-center justify-between mt-4">
 <p className="text-xs text-text-tertiary m-0">Page {pageNumber} of {pageCount} · {total} documents</p>
 <div className="flex gap-2">
 <Button
 type="button" variant="secondary" size="sm"
 disabled={offset === 0 || loading}
 onClick={() => reload(Math.max(0, offset - PAGE_SIZE))}
 >
 Previous
 </Button>
 <Button
 type="button" variant="secondary" size="sm"
 disabled={offset + PAGE_SIZE >= total || loading}
 onClick={() => reload(offset + PAGE_SIZE)}
 >
 Next
 </Button>
 </div>
 </div>
 </>
 )}
 </CardContent>
 </Card>

 {detail && (
 <DocumentDetailDialog
 detail={detail}
 storage={storage}
 onClose={() => setDetail(null)}
 onChanged={() => refreshDetail(detail.id)}
 />
 )}
 </div>
 );
}

function DownloadButton({ document, disabled }: { document: ApiDocument; disabled?: boolean }) {
 const [busy, setBusy] = useState(false);
 return (
 <Button
 type="button"
 variant="ghost"
 size="sm"
 disabled={disabled || busy}
 isLoading={busy}
 onClick={async () => {
 setBusy(true);
 try {
 await downloadDocument(document);
 } catch (error) {
 showToast(apiErrorMessage(error), 'error');
 } finally {
 setBusy(false);
 }
 }}
 >
 <Download aria-hidden="true" size={14} strokeWidth={1.5} className="mr-1.5" />
 Download
 </Button>
 );
}

function UploadPanel({
 storage,
 onUploaded,
}: {
 storage: ApiStorageStatus | null;
 onUploaded: () => void;
}) {
 const [file, setFile] = useState<File | null>(null);
 const [vendors, setVendors] = useState<ApiVendor[]>([]);
 const [vendorId, setVendorId] = useState('');
 const [error, setError] = useState<string | null>(null);
 const [uploading, setUploading] = useState(false);
 const inputRef = useRef<HTMLInputElement | null>(null);
 const configured = storage?.configured ?? false;

 useEffect(() => {
 let cancelled = false;
 ensureTenantContext()
 .then(() => vendorsApi.list())
 .then(list => {
 if (!cancelled) setVendors(list);
 })
 .catch(() => {
 if (!cancelled) setVendors([]);
 });
 return () => {
 cancelled = true;
 };
 }, []);

 const submit = async () => {
 if (!file) {
 setError('Choose a file to upload.');
 return;
 }
 const invalid = validateUploadFile(file, storage);
 if (invalid) {
 setError(invalid);
 return;
 }
 setError(null);
 setUploading(true);
 try {
 const uploaded = await uploadDocument(file, vendorId || undefined);
 showToast(`Uploaded ${uploaded.fileName} — stored in local development storage`, 'success');
 setFile(null);
 if (inputRef.current) inputRef.current.value = '';
 onUploaded();
 } catch (uploadError) {
 setError(apiErrorMessage(uploadError));
 } finally {
 setUploading(false);
 }
 };

 return (
 <Card className="shadow-sm">
 <CardHeader className="border-b border-border px-6 py-4">
 <CardTitle className="text-sm font-semibold uppercase tracking-wider">Upload document</CardTitle>
 </CardHeader>
 <CardContent className="p-6">
 <div className="flex flex-wrap items-end gap-3">
 <label className="flex flex-col gap-1 text-xs font-medium text-text-secondary">
 File (PDF, .txt, .md, .csv)
 <Input
 ref={inputRef}
 type="file"
 accept=".pdf,.txt,.md,.markdown,.csv,application/pdf,text/plain,text/markdown,text/csv"
 disabled={!configured || uploading}
 onChange={event => {
 setFile(event.target.files?.[0] ?? null);
 setError(null);
 }}
 aria-label="File to upload"
 />
 </label>
 <label className="flex flex-col gap-1 text-xs font-medium text-text-secondary">
 Vendor (optional)
 <select
 value={vendorId}
 onChange={event => setVendorId(event.target.value)}
 className={selectCls}
 disabled={!configured || uploading}
 aria-label="Vendor"
 >
 <option value="">No vendor</option>
 {vendors.map(vendor => (
 <option key={vendor.id} value={vendor.id}>{vendor.name} ({vendor.code})</option>
 ))}
 </select>
 </label>
 <Button
 type="button"
 variant="primary"
 disabled={!configured || uploading || file === null}
 isLoading={uploading}
 onClick={() => void submit()}
 >
 <Upload aria-hidden="true" size={14} strokeWidth={1.5} className="mr-1.5" />
 {uploading ? 'Uploading…' : 'Upload'}
 </Button>
 </div>
 {file && !error && (
 <p className="text-xs text-text-tertiary m-0 mt-3">
 {file.name} · {formatBytes(file.size)} — validated again on the server; success is shown
 only after the server confirms storage.
 </p>
 )}
 {error && (
 <p className="text-sm text-risk-critical m-0 mt-3" role="alert">{error}</p>
 )}
 {!configured && storage && (
 <p className="text-sm text-text-secondary m-0 mt-3">
 Uploads are disabled: local development storage is not configured on this server.
 </p>
 )}
 </CardContent>
 </Card>
 );
}

function DocumentDetailDialog({
 detail,
 storage,
 onClose,
 onChanged,
}: {
 detail: ApiDocumentDetail;
 storage: ApiStorageStatus | null;
 onClose: () => void;
 onChanged: () => Promise<void>;
}) {
 const [targetType, setTargetType] = useState<DocumentTargetType>('VENDOR');
 const [options, setOptions] = useState<TargetOption[]>([]);
 const [targetId, setTargetId] = useState('');
 const [optionsError, setOptionsError] = useState<string | null>(null);
 const [busy, setBusy] = useState(false);
 const [error, setError] = useState<string | null>(null);
 const [linkLabels, setLinkLabels] = useState<Record<string, string>>({});

 useEffect(() => {
 let cancelled = false;
 Promise.all(TARGET_TYPES.map(type => loadTargetOptions(type).catch(() => [])))
 .then(all => {
 if (cancelled) return;
 const labels: Record<string, string> = {};
 all.flat().forEach(option => {
 labels[option.id] = option.label;
 });
 setLinkLabels(labels);
 })
 .catch(() => undefined);
 return () => {
 cancelled = true;
 };
 }, []);

 useEffect(() => {
 let cancelled = false;
 loadTargetOptions(targetType)
 .then(list => {
 if (!cancelled) setOptions(list);
 })
 .catch(loadError => {
 if (!cancelled) setOptionsError(apiErrorMessage(loadError));
 });
 return () => {
 cancelled = true;
 };
 }, [targetType]);

 const act = async (work: () => Promise<void>, success: string) => {
 setBusy(true);
 setError(null);
 try {
 await work();
 await onChanged();
 showToast(success, 'success');
 } catch (actError) {
 setError(apiErrorMessage(actError));
 } finally {
 setBusy(false);
 }
 };

 return (
 <Dialog open onClose={onClose} title={detail.fileName} maxWidth="max-w-2xl">
 <dl className="grid grid-cols-2 gap-x-6 gap-y-3 text-sm m-0">
 <div>
 <dt className="text-xs uppercase tracking-wider text-text-tertiary">Type</dt>
 <dd className="m-0 text-text-primary">{detail.fileType}</dd>
 </div>
 <div>
 <dt className="text-xs uppercase tracking-wider text-text-tertiary">Size</dt>
 <dd className="m-0 text-text-primary">{formatBytes(detail.fileSize)}</dd>
 </div>
 <div>
 <dt className="text-xs uppercase tracking-wider text-text-tertiary">Status</dt>
 <dd className="m-0"><StatusBadge status={statusTone(detail.processingStatus)} label={detail.processingStatus} /></dd>
 </div>
 <div>
 <dt className="text-xs uppercase tracking-wider text-text-tertiary">Pages</dt>
 <dd className="m-0 text-text-primary">{detail.pageCount > 0 ? detail.pageCount : '— (text document)'}</dd>
 </div>
 <div className="col-span-2">
 <dt className="text-xs uppercase tracking-wider text-text-tertiary">SHA-256 (server-computed)</dt>
 <dd className="m-0 font-mono text-xs break-all text-text-primary">{detail.sha256}</dd>
 </div>
 <div>
 <dt className="text-xs uppercase tracking-wider text-text-tertiary">Storage</dt>
 <dd className="m-0 text-text-primary">Local development storage</dd>
 </div>
 <div>
 <dt className="text-xs uppercase tracking-wider text-text-tertiary">Uploaded</dt>
 <dd className="m-0 text-text-primary">{formatInstant(detail.createdAt)}</dd>
 </div>
 </dl>
 {storage && <p className="text-xs text-text-tertiary mt-3 mb-0">{storage.warning}</p>}

 <div className="mt-5">
 <DownloadButton document={detail} disabled={storage !== null && !storage.configured} />
 </div>

 <h2 className="text-sm font-semibold uppercase tracking-wider text-text-primary mt-6 mb-2">
 Evidence links ({detail.links.length})
 </h2>
 {detail.links.length === 0 && (
 <p className="text-sm text-text-secondary m-0">
 Not linked to any record yet. Linking records evidence only — it never confirms or
 approves the linked record.
 </p>
 )}
 <ul className="m-0 p-0 list-none space-y-2">
 {detail.links.map(link => (
 <li key={link.id} className="flex items-center justify-between gap-3 rounded-lg border border-border px-3 py-2">
 <span className="text-sm text-text-primary">
 {TARGET_TYPE_LABELS[link.targetType]} · {linkLabels[link.targetId] ?? (
 <span className="font-mono text-xs">{link.targetId.slice(0, 8)}…</span>
 )}
 <span className="text-text-tertiary"> · linked {formatInstant(link.createdAt)}</span>
 </span>
 <Button
 type="button"
 variant="ghost"
 size="sm"
 disabled={busy}
 onClick={() =>
 void act(
 () => unlinkDocument(detail.id, link.id),
 'Evidence link removed — the document and its other links are preserved',
 )
 }
 >
 <Unlink aria-hidden="true" size={14} strokeWidth={1.5} className="mr-1.5" />
 Unlink
 </Button>
 </li>
 ))}
 </ul>

 <div className="flex flex-wrap items-end gap-3 mt-4">
 <label className="flex flex-col gap-1 text-xs font-medium text-text-secondary">
 Link to
 <select
 value={targetType}
 onChange={event => {
 setTargetType(event.target.value as DocumentTargetType);
 setOptions([]);
 setTargetId('');
 setOptionsError(null);
 }}
 className={selectCls}
 aria-label="Target type"
 >
 {TARGET_TYPES.map(type => (
 <option key={type} value={type}>{TARGET_TYPE_LABELS[type]}</option>
 ))}
 </select>
 </label>
 <label className="flex flex-col gap-1 text-xs font-medium text-text-secondary">
 Record
 <select
 value={targetId}
 onChange={event => setTargetId(event.target.value)}
 className={selectCls}
 aria-label="Target record"
 >
 <option value="">Choose a {TARGET_TYPE_LABELS[targetType].toLowerCase()}…</option>
 {options.map(option => (
 <option key={option.id} value={option.id}>{option.label}</option>
 ))}
 </select>
 </label>
 <Button
 type="button"
 variant="primary"
 size="sm"
 disabled={busy || !targetId}
 isLoading={busy}
 onClick={() =>
 void act(
 async () => {
 await linkDocument(detail.id, targetType, targetId);
 },
 `Linked as evidence for this ${TARGET_TYPE_LABELS[targetType].toLowerCase()}`,
 )
 }
 >
 <Link2 aria-hidden="true" size={14} strokeWidth={1.5} className="mr-1.5" />
 Link as evidence
 </Button>
 </div>
 {optionsError && <p className="text-sm text-risk-critical m-0 mt-3" role="alert">{optionsError}</p>}
 {error && <p className="text-sm text-risk-critical m-0 mt-3" role="alert">{error}</p>}
 </Dialog>
 );
}
