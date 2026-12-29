// src/features/audit/AuditLogWorkspace.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import {
 ArrowRight, History, ShieldAlert, ShieldCheck, ShieldQuestion, ShieldX,
} from 'lucide-react';
import { Button, EmptyState, Skeleton } from '../../shared/ui/core';
import {
 DataTable, DetailDrawer, FilterBar, MetadataList, PageHeader, ReferenceId, SectionHeading, StatusChip,
} from '../../shared/ui/ledger';
import { LineageRail } from '../../shared/ui/interiors';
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

function verificationChip(state: ApiAuditVerification['state']) {
 if (state === 'VERIFIED') return <StatusChip tone="low" label="VERIFIED" />;
 if (state === 'FAILED') return <StatusChip tone="critical" label="FAILED" />;
 if (state === 'INCOMPLETE') return <StatusChip tone="moderate" label="INCOMPLETE" />;
 return <StatusChip tone="neutral" label="UNAVAILABLE" />;
}

function verificationIcon(state: ApiAuditVerification['state']) {
 if (state === 'VERIFIED') return <ShieldCheck aria-hidden="true" size={16} strokeWidth={1.5} className="text-status-success" />;
 if (state === 'FAILED') return <ShieldX aria-hidden="true" size={16} strokeWidth={1.5} className="text-risk-critical" />;
 if (state === 'INCOMPLETE') return <ShieldQuestion aria-hidden="true" size={16} strokeWidth={1.5} className="text-risk-high" />;
 return <ShieldAlert aria-hidden="true" size={16} strokeWidth={1.5} className="text-text-tertiary" />;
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

 const total = page?.total ?? 0;
 const rangeStart = total === 0 ? 0 : offset + 1;
 const rangeEnd = Math.min(offset + PAGE_SIZE, total);
 const hasFilters = Object.values(applied).some((value) => value && value.trim());

 const filterLabels: Record<keyof FilterDraft, string> = {
 from: 'From (UTC, inclusive)',
 to: 'To (UTC, exclusive)',
 actorId: 'Actor ID',
 action: 'Action',
 entityType: 'Target category',
 entityId: 'Target ID',
 };
 const appliedChips = (Object.entries(applied) as [keyof FilterDraft, string | undefined][])
 .filter((entry): entry is [keyof FilterDraft, string] => Boolean(entry[1]?.trim()))
 .map(([key, value]) => ({
 label: `${filterLabels[key]}: ${value}`,
 onRemove: () => {
 setDraft((prev) => ({ ...prev, [key]: '' }));
 setOffset(0);
 setApplied((prev) => ({ ...prev, [key]: '' }));
 },
 }));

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
 <div className="space-y-6 pb-28">
 <div>
 <PageHeader
 reference="Governance"
 title="Audit Log"
 description={page?.notice ?? AUDIT_NOTICE}
 />
 <p className="text-body-secondary">
 Read-only. Events cannot be edited or deleted here. A verified chain proves recorded
 events were not altered; it does not prove every change was captured.
 </p>
 </div>

 <section aria-label="Chain verification" className="vx-ink p-6"><div aria-hidden="true" className="vx-ink-glow" /><div className="relative"><p className="vx-kicker vx-kicker-lime m-0 mb-2">Hash chain · append-only</p>
 <SectionHeading
 title="Chain verification"
 actions={(
 <span className="flex items-center gap-2">
 {verification ? verificationIcon(verification.state) : (
 <ShieldQuestion aria-hidden="true" size={16} strokeWidth={1.5} className="text-text-tertiary" />
 )}
 {verification && verificationChip(verification.state)}
 <Button type="button" size="sm" onClick={() => void runVerification()} disabled={verifying}>
 {verifying ? 'Verifying…' : 'Verify chain'}
 </Button>
 </span>
 )}
 />
 <div className="space-y-3">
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
 </div>
 </div></section>

 <section aria-label="Filters" className="vx-panel p-5">
 <SectionHeading title="Filters" />
 <div className="space-y-4">
 <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3">
 {filterField('from', 'From (UTC, inclusive)', '', 'datetime-local')}
 {filterField('to', 'To (UTC, exclusive)', '', 'datetime-local')}
 {filterField('action', 'Action', 'e.g. REPORT_EXPORTED')}
 {filterField('entityType', 'Target category', 'e.g. VENDOR')}
 {filterField('entityId', 'Target ID', 'Exact target identifier')}
 {filterField('actorId', 'Actor ID', 'Exact actor identifier')}
 </div>
 <FilterBar chips={appliedChips} onClearAll={appliedChips.length > 0 ? resetFilters : undefined}>
 <Button type="button" size="sm" onClick={applyFilters}>Apply filters</Button>
 <Button type="button" size="sm" variant="secondary" onClick={resetFilters}>
 Reset filters
 </Button>
 <span className="text-xs text-text-tertiary">
 Structured filters only; free-text search is not offered over the audit chain.
 </span>
 </FilterBar>
 </div>
 </section>

 {loading ? (
 <div className="vx-panel p-5 space-y-2" aria-busy="true">
 <Skeleton className="h-5 w-1/3" />
 <Skeleton className="h-5 w-full" />
 <Skeleton className="h-5 w-full" />
 <Skeleton className="h-5 w-2/3" />
 </div>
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
 <DataTable
 caption="Persisted audit events, newest first"
 columns={[
 { key: 'seq', header: 'Seq', numeric: true, render: (event) => <span className="font-mono text-xs text-text-secondary">{event.seq}</span> },
 { key: 'timestamp', header: 'Timestamp (UTC)', render: (event) => <span className="font-mono text-xs text-text-primary">{formatTimestamp(event.createdAt)}</span> },
 { key: 'actor', header: 'Actor', render: (event) => <span className="font-mono text-xs text-text-primary">{actorLabel(event.actorType, event.actorId)}</span> },
 { key: 'action', header: 'Action', render: (event) => <StatusChip tone="info" label={event.action} /> },
 {
 key: 'target',
 header: 'Target',
 render: (event) => (
 <span>
 <span className="block text-xs font-medium text-text-secondary">{event.entityType}</span>
 {event.entityId
 ? <ReferenceId value={event.entityId} />
 : <span className="block text-xs font-mono text-text-tertiary mt-0.5">Target unavailable</span>}
 </span>
 ),
 },
 {
 key: 'inspect',
 header: 'Inspect',
 render: (event) => (
 <button
 type="button"
 onClick={() => void openDetail(event.id)}
 className="inline-flex items-center gap-1 px-2.5 py-1 text-xs font-medium text-text-secondary bg-base hover:bg-surface-hover vx-inset transition-colors focus:ring-2 focus:ring-info outline-none"
 >
 Inspect <ArrowRight aria-hidden="true" size={16} strokeWidth={1.5} />
 </button>
 ),
 },
 ]}
 rows={page.events}
 rowKey={(event) => event.id}
 />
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

 <DetailDrawer
 open={Boolean(selected || detailLoading || detailError)}
 title="Audit event detail"
 reference={selected?.id}
 onClose={() => { setSelected(null); setDetailError(null); }}
 >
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
 <MetadataList items={[
 { term: 'Sequence', value: <span className="font-mono">{selected.seq}</span> },
 { term: 'Timestamp (UTC)', value: <span className="font-mono">{formatTimestamp(selected.createdAt)}</span> },
 { term: 'Action', value: <span className="font-mono">{selected.action}</span> },
 { term: 'Actor', value: <span className="font-mono break-all">{actorLabel(selected.actorType, selected.actorId)}</span> },
 {
 term: 'Target',
 value: (
 <span className="font-mono break-all">
 {selected.entityType}: {selected.entityId ?? 'Target unavailable'}
 </span>
 ),
 },
 ]} />

 <div>
 <h3 className="text-xs font-medium text-text-secondary m-0 mb-1">Recorded details</h3>
 <pre className="p-3 text-xs font-mono whitespace-pre-wrap break-all bg-base vx-inset text-text-primary m-0">
 {JSON.stringify(selected.details, null, 2)}
 </pre>
 </div>

 <div className="space-y-2">
 <h3 className="text-xs font-medium text-text-secondary m-0">Chain context</h3>
 <div className="vx-inset p-4">
 <LineageRail ariaLabel="Hash chain lineage for this event" nodes={[
 { title: 'Previous hash', tone: 'plain', detail: <span className="font-mono text-xs break-all"><ReferenceId value={selected.prevHash} label={selected.prevHash} /></span> },
 { title: 'Event hash', tone: 'lime', meta: `seq ${selected.seq}`, detail: <span className="font-mono text-xs break-all"><ReferenceId value={selected.eventHash} label={selected.eventHash} /></span> },
 ]} />
 </div>
 <p className="text-text-tertiary m-0">
 Hashes are shown as stored. Use Verify chain to recompute the whole tenant chain;
 a single event cannot prove its own integrity.
 </p>
 </div>
 </div>
 ) : null}

 <div className="flex items-center justify-end pt-4 mt-4 border-t border-border">
 <Button
 type="button"
 variant="secondary"
 size="sm"
 onClick={() => { setSelected(null); setDetailError(null); }}
 >
 Back to audit log
 </Button>
 </div>
 </DetailDrawer>
 </div>
 );
}