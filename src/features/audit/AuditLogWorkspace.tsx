// src/features/audit/AuditLogWorkspace.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import {
 ArrowRight, Clock, History, ShieldAlert, ShieldCheck, ShieldQuestion, ShieldX, User, X,
} from 'lucide-react';
import {
 Button, Card, CardContent, EmptyState, Eyebrow, Skeleton, StatusBadge,
} from '../../shared/ui/core';
import { Input } from '../../shared/ui/forms';
import {
 AUDIT_NOTICE,
 apiErrorMessage,
 apiErrorStatus,
 auditApi,
 type ApiAuditEventDetail,
 type ApiAuditEventPage,
 type ApiAuditVerification,
 type AuditFilterValues,
} from './api';

/**
 * Real Audit Log workspace (M3.16) — persisted hash-chained audit events
 * from /api/v1/audit-log only. No demo records, no local/session records,
 * no simulated verification, no edit or delete. Listing is paginated and
 * filtered server-side; the detail inspector shows the stored payload
 * (credential-shaped keys redacted server-side) and chain hashes exactly
 * as persisted. Verification runs only on explicit request and its result
 * is shown exactly as returned.
 */

const PAGE_SIZE = 25;
const labelCls = 'block text-xs font-medium text-text-secondary mb-1';

interface FilterDraft {
 from: string;
 to: string;
 actorId: string;
 action: string;
 entityType: string;
 entityId: string;
}

const EMPTY_FILTERS: FilterDraft = {
 from: '', to: '', actorId: '', action: '', entityType: '', entityId: '',
};

/** datetime-local value interpreted as UTC, as the filter labels state. */
function toUtcInstant(value: string): string {
 if (!value) return '';
 return value.length === 16 ? `${value}:00Z` : `${value}Z`;
}

function toFilterValues(draft: FilterDraft): AuditFilterValues {
 return {
 from: toUtcInstant(draft.from),
 to: toUtcInstant(draft.to),
 actorId: draft.actorId,
 action: draft.action.trim().toUpperCase(),
 entityType: draft.entityType.trim().toUpperCase(),
 entityId: draft.entityId,
 };
}

function formatTimestamp(iso: string): string {
 const date = new Date(iso);
 return Number.isNaN(date.getTime()) ? iso : date.toISOString().replace('T', ' ').replace(/\.\d+Z$/, ' UTC');
}

function actorLabel(actorType: string, actorId: string | null): string {
 if (!actorId) return 'Unknown actor';
 return `${actorType} · ${actorId}`;
}

function verificationBadge(state: ApiAuditVerification['state']) {
 if (state === 'VERIFIED') return <StatusBadge status="success" label="VERIFIED" />;
 if (state === 'FAILED') return <StatusBadge status="critical" label="FAILED" />;
 if (state === 'INCOMPLETE') return <StatusBadge status="warning" label="INCOMPLETE" />;
 return <StatusBadge status="info" label="UNAVAILABLE" />;
}

function verificationIcon(state: ApiAuditVerification['state']) {
 if (state === 'VERIFIED') return <ShieldCheck aria-hidden="true" size={18} className="text-status-success" />;
 if (state === 'FAILED') return <ShieldX aria-hidden="true" size={18} className="text-risk-critical" />;
 if (state === 'INCOMPLETE') return <ShieldQuestion aria-hidden="true" size={18} className="text-risk-high" />;
 return <ShieldAlert aria-hidden="true" size={18} className="text-text-tertiary" />;
}

export function AuditLogWorkspace() {
 const [draft, setDraft] = useState<FilterDraft>(EMPTY_FILTERS);
 const [applied, setApplied] = useState<AuditFilterValues>({});
 const [offset, setOffset] = useState(0);
 const [page, setPage] = useState<ApiAuditEventPage | null>(null);
 const [loading, setLoading] = useState(true);
 const [error, setError] = useState<string | null>(null);
 const [errorStatus, setErrorStatus] = useState(0);
 const [selected, setSelected] = useState<ApiAuditEventDetail | null>(null);
 const [detailLoading, setDetailLoading] = useState(false);
 const [detailError, setDetailError] = useState<string | null>(null);
 const [verification, setVerification] = useState<ApiAuditVerification | null>(null);
 const [verifying, setVerifying] = useState(false);
 const [verifyError, setVerifyError] = useState<string | null>(null);
 const requestSeq = useRef(0);

 const load = useCallback(async (filters: AuditFilterValues, pageOffset: number) => {
 const seq = ++requestSeq.current;
 setLoading(true);
 setError(null);
 try {
 const result = await auditApi.list(filters, PAGE_SIZE, pageOffset);
 if (requestSeq.current !== seq) return;
 setPage(result);
 } catch (err) {
 if (requestSeq.current !== seq) return;
 setPage(null);
 setError(apiErrorMessage(err));
 setErrorStatus(apiErrorStatus(err));
 } finally {
 if (requestSeq.current === seq) setLoading(false);
 }
 }, []);

 useEffect(() => {
 void load(applied, offset);
 }, [applied, offset, load]);

 const applyFilters = () => {
 setOffset(0);
 setApplied(toFilterValues(draft));
 };

 const resetFilters = () => {
 setDraft(EMPTY_FILTERS);
 setOffset(0);
 setApplied({});
 };

 const openDetail = async (id: string) => {
 setDetailLoading(true);
 setDetailError(null);
 setSelected(null);
 try {
 setSelected(await auditApi.detail(id));
 } catch (err) {
 setDetailError(apiErrorMessage(err));
 } finally {
 setDetailLoading(false);
 }
 };

 const runVerification = async () => {
 setVerifying(true);
 setVerifyError(null);
 try {
 setVerification(await auditApi.verify());
 } catch (err) {
 // A failed request is not a verification result; never show stale success.
 setVerification(null);
 setVerifyError(apiErrorMessage(err));
 } finally {
 setVerifying(false);
 }
 };

 useEffect(() => {
 if (!selected && !detailLoading && !detailError) return undefined;
 const handleEscape = (e: KeyboardEvent) => {
 if (e.key === 'Escape') {
 setSelected(null);
 setDetailError(null);
 }
 };
 document.addEventListener('keydown', handleEscape);
 return () => document.removeEventListener('keydown', handleEscape);
 }, [selected, detailLoading, detailError]);

 const total = page?.total ?? 0;
 const rangeStart = total === 0 ? 0 : offset + 1;
 const rangeEnd = Math.min(offset + PAGE_SIZE, total);
 const hasFilters = Object.values(applied).some((value) => value && value.trim());

 const filterField = (
 key: keyof FilterDraft,
 label: string,
 placeholder: string,
 type: 'text' | 'datetime-local' = 'text',
 ) => (
 <div>
 <label htmlFor={`audit-filter-${key}`} className={labelCls}>{label}</label>
 <Input
 id={`audit-filter-${key}`}
 type={type}
 value={draft[key]}
 placeholder={placeholder}
 onChange={(e) => setDraft((prev) => ({ ...prev, [key]: e.target.value }))}
 />
 </div>
 );

 return (
 <div className="space-y-6 max-w-7xl mx-auto pb-28 animate-in fade-in duration-300">
 <div className="border-b border-border pb-6">
 <Eyebrow>Governance</Eyebrow>
 <h1 className="text-page-title">Audit Log</h1>
 <p className="text-body-secondary mt-1">{page?.notice ?? AUDIT_NOTICE}</p>
 <p className="text-body-secondary mt-1">
 Read-only. Events cannot be edited or deleted here. A verified chain proves recorded
 events were not altered; it does not prove every change was captured.
 </p>
 </div>

 <Card className="shadow-sm">
 <CardContent className="p-4 space-y-3">
 <div className="flex flex-wrap items-center justify-between gap-3">
 <div className="flex items-center gap-2">
 {verification ? verificationIcon(verification.state) : (
 <ShieldQuestion aria-hidden="true" size={18} className="text-text-tertiary" />
 )}
 <h2 className="text-sm font-bold text-text-primary">Chain verification</h2>
 {verification && verificationBadge(verification.state)}
 </div>
 <Button type="button" size="sm" onClick={() => void runVerification()} disabled={verifying}>
 {verifying ? 'Verifying…' : 'Verify chain'}
 </Button>
 </div>
 {verifyError && (
 <p role="alert" className="text-xs text-risk-critical">
 Verification request failed: {verifyError}. No integrity conclusion is available.
 </p>
 )}
 {verification ? (
 <div className="text-xs text-text-secondary space-y-1">
 <p>{verification.reason}</p>
 <p>
 Checked {formatTimestamp(verification.verifiedAt)} · {verification.totalEvents} recorded
 event{verification.totalEvents === 1 ? '' : 's'}
 {verification.eventsChecked !== null && <> · {verification.eventsChecked} checked</>}
 {verification.firstSeq !== null && verification.lastSeq !== null && (
 <> · sequence {verification.firstSeq}–{verification.lastSeq}</>
 )}
 {verification.firstBadSeq !== null && (
 <> · first broken sequence {verification.firstBadSeq}</>
 )}
 </p>
 </div>
 ) : (
 !verifyError && (
 <p className="text-xs text-text-secondary">
 Not verified yet in this session. Verification recomputes this tenant&apos;s whole
 recorded chain and changes nothing.
 </p>
 )
 )}
 </CardContent>
 </Card>

 <Card className="shadow-sm">
 <CardContent className="p-4 space-y-4">
 <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3">
 {filterField('from', 'From (UTC, inclusive)', '', 'datetime-local')}
 {filterField('to', 'To (UTC, exclusive)', '', 'datetime-local')}
 {filterField('action', 'Action', 'e.g. REPORT_EXPORTED')}
 {filterField('entityType', 'Target category', 'e.g. VENDOR')}
 {filterField('entityId', 'Target ID', 'Exact target identifier')}
 {filterField('actorId', 'Actor ID', 'Exact actor identifier')}
 </div>
 <div className="flex flex-wrap items-center gap-2">
 <Button type="button" size="sm" onClick={applyFilters}>Apply filters</Button>
 <Button type="button" size="sm" variant="secondary" onClick={resetFilters}>
 Reset filters
 </Button>
 <span className="text-xs text-text-tertiary">
 Structured filters only; free-text search is not offered over the audit chain.
 </span>
 </div>
 </CardContent>
 </Card>

 {loading ? (
 <Card className="shadow-sm">
 <CardContent className="p-4 space-y-2" aria-busy="true">
 <Skeleton className="h-5 w-1/3" />
 <Skeleton className="h-5 w-full" />
 <Skeleton className="h-5 w-full" />
 <Skeleton className="h-5 w-2/3" />
 </CardContent>
 </Card>
 ) : error ? (
 <EmptyState
 icon={ShieldAlert}
 title={errorStatus === 403 ? 'Audit Log requires owner or admin role' : 'Audit events could not be loaded'}
 description={error}
 whatItIs="Persisted audit events generated by supported Validexia operations."
 whyItsEmpty={
 errorStatus === 403
 ? 'Your tenant role does not include audit log access.'
 : 'The audit log request failed; no records are shown rather than stale or sample data.'
 }
 actionLabel="Retry"
 onAction={() => void load(applied, offset)}
 />
 ) : page && page.events.length > 0 ? (
 <>
 <Card className="overflow-hidden shadow-sm">
 <div className="overflow-x-auto">
 <table className="w-full text-left text-sm whitespace-nowrap">
 <caption className="sr-only">Persisted audit events, newest first</caption>
 <thead className="bg-surface-hover border-b border-border text-label">
 <tr>
 <th scope="col" className="py-3 px-5 font-bold uppercase tracking-wider text-[11px]">Seq</th>
 <th scope="col" className="py-3 px-4 font-bold uppercase tracking-wider text-[11px]">Timestamp (UTC)</th>
 <th scope="col" className="py-3 px-4 font-bold uppercase tracking-wider text-[11px]">Actor</th>
 <th scope="col" className="py-3 px-4 font-bold uppercase tracking-wider text-[11px]">Action</th>
 <th scope="col" className="py-3 px-4 font-bold uppercase tracking-wider text-[11px]">Target</th>
 <th scope="col" className="py-3 px-5 text-right font-bold uppercase tracking-wider text-[11px]">
 <span className="sr-only">Inspect</span>
 </th>
 </tr>
 </thead>
 <tbody className="divide-y divide-border-subtle bg-surface">
 {page.events.map((event) => (
 <tr key={event.id} className="hover:bg-surface-hover transition-colors">
 <td className="py-3.5 px-5 font-mono text-xs text-text-secondary">{event.seq}</td>
 <td className="py-3.5 px-4">
 <div className="font-mono text-xs text-text-primary flex items-center gap-1.5">
 <Clock aria-hidden="true" size={12} className="text-text-tertiary" />
 {formatTimestamp(event.createdAt)}
 </div>
 </td>
 <td className="py-3.5 px-4">
 <div className="text-xs text-text-primary flex items-center gap-1.5">
 <User aria-hidden="true" size={13} className="text-text-tertiary" />
 <span className="font-mono">{actorLabel(event.actorType, event.actorId)}</span>
 </div>
 </td>
 <td className="py-3.5 px-4">
 <span className="px-2 py-0.5 rounded text-[10px] font-semibold uppercase tracking-wider bg-info/10 text-info border border-info/30">
 {event.action}
 </span>
 </td>
 <td className="py-3.5 px-4">
 <div className="text-xs font-semibold text-text-secondary">{event.entityType}</div>
 <div className="text-[11px] font-mono text-text-tertiary mt-0.5">
 {event.entityId ?? 'Target unavailable'}
 </div>
 </td>
 <td className="py-3.5 px-5 text-right">
 <button
 type="button"
 onClick={() => void openDetail(event.id)}
 className="inline-flex items-center gap-1 px-2.5 py-1 text-xs font-semibold text-text-secondary bg-base hover:bg-surface-hover border border-border rounded-md transition-colors focus:ring-2 focus:ring-info outline-none"
 >
 Inspect <ArrowRight aria-hidden="true" size={12} />
 </button>
 </td>
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 </Card>
 <div className="flex flex-wrap items-center justify-between gap-3 text-xs text-text-secondary">
 <span aria-live="polite">
 Showing {rangeStart}–{rangeEnd} of {total} event{total === 1 ? '' : 's'}
 </span>
 <div className="flex items-center gap-2">
 <Button
 type="button"
 size="sm"
 variant="secondary"
 disabled={offset === 0}
 onClick={() => setOffset(Math.max(0, offset - PAGE_SIZE))}
 >
 Previous
 </Button>
 <Button
 type="button"
 size="sm"
 variant="secondary"
 disabled={offset + PAGE_SIZE >= total}
 onClick={() => setOffset(offset + PAGE_SIZE)}
 >
 Next
 </Button>
 </div>
 </div>
 </>
 ) : (
 <EmptyState
 icon={History}
 title={hasFilters ? 'No audit events match these filters' : 'No audit events recorded yet'}
 description={
 hasFilters
 ? 'No persisted audit events match the applied filters.'
 : 'Supported Validexia operations have not generated audit events for this tenant yet.'
 }
 whatItIs="Persisted audit events generated by supported Validexia operations."
 whyItsEmpty={
 hasFilters
 ? 'The applied structured filters excluded every recorded event.'
 : 'There is nothing recorded to display; no sample events are shown.'
 }
 actionLabel={hasFilters ? 'Reset filters' : undefined}
 onAction={hasFilters ? resetFilters : undefined}
 />
 )}

 {(selected || detailLoading || detailError) && createPortal(
 <div
 role="dialog"
 aria-modal="true"
 aria-labelledby="audit-detail-title"
 className="fixed inset-0 z-[100] flex items-center justify-center bg-black/40 p-4 animate-in fade-in duration-200"
 onClick={() => { setSelected(null); setDetailError(null); }}
 >
 <div
 className="bg-surface rounded-2xl max-w-3xl w-full max-h-[90vh] overflow-y-auto shadow-lg p-6 space-y-5"
 onClick={(e) => e.stopPropagation()}
 >
 <div className="flex items-start justify-between border-b border-border pb-4">
 <div>
 <h2 id="audit-detail-title" className="text-base font-bold text-text-primary">
 Audit event detail
 </h2>
 {selected && (
 <p className="font-mono text-[11px] text-text-tertiary mt-1 break-all">{selected.id}</p>
 )}
 </div>
 <button
 type="button"
 onClick={() => { setSelected(null); setDetailError(null); }}
 className="p-1.5 rounded-lg hover:bg-surface-hover text-text-tertiary hover:text-text-primary transition-colors focus:ring-2 focus:ring-info outline-none"
 aria-label="Close audit event detail"
 >
 <X aria-hidden="true" size={18} />
 </button>
 </div>

 {detailLoading ? (
 <div className="space-y-2" aria-busy="true">
 <Skeleton className="h-5 w-1/3" />
 <Skeleton className="h-5 w-full" />
 <Skeleton className="h-5 w-2/3" />
 </div>
 ) : detailError ? (
 <p role="alert" className="text-xs text-risk-critical">
 Event detail could not be loaded: {detailError}
 </p>
 ) : selected ? (
 <div className="space-y-4 text-xs">
 <div className="grid grid-cols-2 md:grid-cols-3 gap-4 p-4 bg-base border border-border rounded-xl">
 <div>
 <span className="text-[10px] font-semibold uppercase tracking-wider text-text-tertiary block mb-1">Sequence</span>
 <span className="font-mono text-text-primary">{selected.seq}</span>
 </div>
 <div>
 <span className="text-[10px] font-semibold uppercase tracking-wider text-text-tertiary block mb-1">Timestamp (UTC)</span>
 <span className="font-mono text-text-primary">{formatTimestamp(selected.createdAt)}</span>
 </div>
 <div>
 <span className="text-[10px] font-semibold uppercase tracking-wider text-text-tertiary block mb-1">Action</span>
 <span className="font-mono text-text-primary">{selected.action}</span>
 </div>
 <div>
 <span className="text-[10px] font-semibold uppercase tracking-wider text-text-tertiary block mb-1">Actor</span>
 <span className="font-mono text-text-primary break-all">
 {actorLabel(selected.actorType, selected.actorId)}
 </span>
 </div>
 <div>
 <span className="text-[10px] font-semibold uppercase tracking-wider text-text-tertiary block mb-1">Target</span>
 <span className="font-mono text-text-primary break-all">
 {selected.entityType}: {selected.entityId ?? 'Target unavailable'}
 </span>
 </div>
 </div>

 <div>
 <span className="text-[10px] font-semibold uppercase tracking-wider text-text-tertiary block mb-1">
 Recorded details
 </span>
 <pre className="p-3 text-[11px] font-mono whitespace-pre-wrap break-all bg-base border border-border rounded-lg text-text-primary">
 {JSON.stringify(selected.details, null, 2)}
 </pre>
 </div>

 <div className="space-y-2">
 <span className="text-[10px] font-semibold uppercase tracking-wider text-text-tertiary block">
 Chain context
 </span>
 <div className="p-3 bg-base border border-border rounded-lg font-mono text-[11px] space-y-1 break-all">
 <p><span className="text-text-tertiary">Previous hash:</span> {selected.prevHash}</p>
 <p><span className="text-text-tertiary">Event hash:</span> {selected.eventHash}</p>
 </div>
 <p className="text-text-tertiary">
 Hashes are shown as stored. Use Verify chain to recompute the whole tenant chain;
 a single event cannot prove its own integrity.
 </p>
 </div>
 </div>
 ) : null}

 <div className="flex items-center justify-end pt-4 border-t border-border">
 <Button
 type="button"
 variant="secondary"
 size="sm"
 onClick={() => { setSelected(null); setDetailError(null); }}
 >
 Back to audit log
 </Button>
 </div>
 </div>
 </div>,
 document.body,
 )}
 </div>
 );
}
