import { useCallback, useEffect, useState } from 'react';
import { CalendarClock, Plus } from 'lucide-react';
import { Button, EmptyState } from '../../shared/ui/core';
import { DataTable, DetailDrawer, FilterBar, MetadataList, MetricStrip, PageHeader, SectionHeading, StatusChip } from '../../shared/ui/ledger';
import { Input, Textarea } from '../../shared/ui/forms';
import { HeatStrip, Panel } from '../../shared/ui/interiors';
import { Dialog } from '../../shared/ui/Dialog';
import { showToast } from '../../shared/ui/toast';
import type { TenantContext } from '../../shared/api/session';
import { DocumentEvidenceSection } from '../documents/DocumentEvidenceSection';
import type { ApiMonitoringDetail, ApiMonitoringRecord, ReviewOutcome, TargetType } from './api';
import {
 CADENCE_LABELS,
 EVENT_STATUS_LABELS,
 HONEST_NOTICE,
 RECORD_STATUS_LABELS,
 REVIEW_OUTCOME_LABELS,
 TARGET_TYPE_LABELS,
 apiErrorMessage,
 closeRecord,
 createRecord,
 createReview,
 formatDate,
 formatInstant,
 isManager,
 loadRecordDetail,
 loadRecords,
 loadTargetOptions,
 pauseRecord,
 updateRecord,
 userLabel,
 type TargetOption,
} from './service';

/**
 * Real Monitoring workspace (M3.14) — server records only, no demo data.
 * Monitoring records track review ownership and cadence. Risk events are
 * generated from supported changes within Validexia or entered by users.
 * External continuous monitoring is not enabled.
 */

const selectCls = 'flex h-10 rounded-full border border-border bg-surface px-4 py-1 text-sm shadow-sm transition-colors hover:border-border-strong';
const labelCls = 'block text-xs font-medium text-text-secondary mb-1';
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function recordBadge(record: ApiMonitoringRecord) {
 const tone = record.status === 'CLOSED' ? 'low'
 : record.status === 'PAUSED' ? 'moderate'
 : record.overdue ? 'critical' : 'info';
 return <StatusChip tone={tone} label={RECORD_STATUS_LABELS[record.status] ?? record.status} />;
}

export function MonitoringWorkspace() {
 const [records, setRecords] = useState<ApiMonitoringRecord[] | null>(null);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [error, setError] = useState<string | null>(null);
 const [busy, setBusy] = useState(false);
 const [targetTypeFilter, setTargetTypeFilter] = useState('');
 const [statusFilter, setStatusFilter] = useState('');
 const [ownerFilter, setOwnerFilter] = useState('');
 const [overdueFilter, setOverdueFilter] = useState('');
 const [detail, setDetail] = useState<ApiMonitoringDetail | null>(null);
 const [createOpen, setCreateOpen] = useState(false);

 const load = useCallback(async () => {
 try {
 const result = await loadRecords({
 targetType: targetTypeFilter || undefined,
 status: statusFilter || undefined,
 ownerUserId: ownerFilter.trim() || undefined,
 overdue: overdueFilter === '' ? undefined : overdueFilter === 'true',
 });
 setRecords(result.records);
 setTenant(result.tenant);
 setError(null);
 } catch (loadError) {
 setError(apiErrorMessage(loadError));
 setRecords([]);
 }
 }, [targetTypeFilter, statusFilter, ownerFilter, overdueFilter]);

 useEffect(() => { void load(); }, [load]);

 const openDetail = useCallback(async (monitoringId: string) => {
 try {
 setDetail(await loadRecordDetail(monitoringId));
 } catch (loadError) {
 showToast(apiErrorMessage(loadError), 'error');
 }
 }, []);

 const refreshDetail = useCallback(async (monitoringId: string) => {
 await openDetail(monitoringId);
 await load();
 }, [openDetail, load]);

 const overdueCount = (records ?? []).filter(record => record.overdue).length;
 const openEvents = (records ?? []).reduce((sum, record) => sum + record.openEventCount, 0);

 return (
 <div className="space-y-6">
 <PageHeader
 reference="Risk Operations"
 title="Monitoring"
 description={HONEST_NOTICE}
 actions={<Button onClick={() => setCreateOpen(true)}><Plus aria-hidden="true" size={16} strokeWidth={1.5} className="mr-1.5" /> New monitoring record</Button>}
 />

 <MetricStrip ariaLabel="Monitoring summary" items={[
 { label: 'Records shown', value: records?.length ?? '—', detail: 'matching filters' },
 { label: 'Overdue reviews', value: overdueCount, detail: `of ${records?.length ?? 0} shown`, tone: overdueCount > 0 ? 'critical' : 'default' },
 { label: 'Open risk events', value: openEvents, detail: 'across records shown', tone: openEvents > 0 ? 'warning' : 'default' },
 { label: 'Your role', value: <span className="capitalize text-base">{tenant?.role ?? '—'}</span> },
 ]} />

 {records !== null && records.length > 0 && (
 <Panel kicker="Review cadence" title={overdueCount > 0 ? `${overdueCount} overdue review${overdueCount === 1 ? '' : 's'}` : 'All reviews inside cadence'} description="One cell per record shown: cadence label, red when the next review date has passed.">
 <HeatStrip
 ariaLabel={`Monitoring cadence: ${records.map(r => `${r.targetLabel ?? r.targetId.slice(0, 8)} ${CADENCE_LABELS[r.cadence] ?? r.cadence}${r.overdue ? ' overdue' : ''}`).join(', ')}`}
 cells={records.map(r => ({
 label: r.overdue ? 'Overdue' : (CADENCE_LABELS[r.cadence] ?? r.cadence),
 tone: r.overdue ? 'bad' as const : r.openEventCount > 0 ? 'warn' as const : 'ok' as const,
 title: `${r.targetLabel ?? r.targetId.slice(0, 8)} — next review ${formatDate(r.nextReviewAt)}${r.overdue ? ' (overdue)' : ''}`,
 }))}
 />
 </Panel>
 )}

 <section>
 <SectionHeading title="Portfolio" count={records?.length} />
 <FilterBar
 chips={[
 ...(targetTypeFilter ? [{ label: `Target type: ${TARGET_TYPE_LABELS[targetTypeFilter] ?? targetTypeFilter}`, onRemove: () => setTargetTypeFilter('') }] : []),
 ...(statusFilter ? [{ label: `Status: ${RECORD_STATUS_LABELS[statusFilter] ?? statusFilter}`, onRemove: () => setStatusFilter('') }] : []),
 ...(ownerFilter ? [{ label: 'Owner: Mine', onRemove: () => setOwnerFilter('') }] : []),
 ...(overdueFilter ? [{ label: `Review due: ${overdueFilter === 'true' ? 'Overdue only' : 'Not overdue'}`, onRemove: () => setOverdueFilter('') }] : []),
 ]}
 onClearAll={() => { setTargetTypeFilter(''); setStatusFilter(''); setOwnerFilter(''); setOverdueFilter(''); }}
 >
 <label className="text-xs text-text-secondary">Target type
 <select aria-label="Target type filter" className={`${selectCls} mt-1`} value={targetTypeFilter} onChange={e => setTargetTypeFilter(e.target.value)}>
 <option value="">All target types</option>
 {Object.entries(TARGET_TYPE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Status
 <select aria-label="Status filter" className={`${selectCls} mt-1`} value={statusFilter} onChange={e => setStatusFilter(e.target.value)}>
 <option value="">All statuses</option>
 {Object.entries(RECORD_STATUS_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Owner
 <select aria-label="Owner filter" className={`${selectCls} mt-1`} value={ownerFilter} onChange={e => setOwnerFilter(e.target.value)}>
 <option value="">All owners</option>
 {tenant && <option value={tenant.userId}>Mine</option>}
 </select></label>
 <label className="text-xs text-text-secondary">Review due
 <select aria-label="Overdue filter" className={`${selectCls} mt-1`} value={overdueFilter} onChange={e => setOverdueFilter(e.target.value)}>
 <option value="">Any due state</option>
 <option value="true">Overdue only</option>
 <option value="false">Not overdue</option>
 </select></label>
 </FilterBar>

 {records !== null && records.length === 0 && !error && (
 <EmptyState icon={CalendarClock} title="No monitoring records"
 description="Create a monitoring record for a vendor, fourth party, arrangement, internal system, or access grant to track review ownership and cadence."
 whatItIs="Monitoring records track who reviews a target and how often. Supported changes within Validexia then raise risk events for actively monitored targets."
 whyItsEmpty="No record matches the current filters, or none has been created yet."
 actionLabel="New monitoring record" onAction={() => setCreateOpen(true)} />
 )}
 {!(records !== null && records.length === 0 && !error) && (
 <DataTable
 caption="Monitoring records register"
 rows={records ?? []}
 rowKey={record => record.id}
 state={records === null ? 'loading' : error ? 'error' : 'ready'}
 errorMessage={error ?? undefined}
 columns={[
 {
 key: 'target', header: 'Target',
 render: record => (
 <>
 {record.targetLabel
 ? <p className="font-medium text-text-primary m-0">{record.targetLabel}</p>
 : <p className="font-mono text-xs text-text-primary m-0">{record.targetId.slice(0, 8)}</p>}
 <p className="text-xs text-text-secondary m-0">{TARGET_TYPE_LABELS[record.targetType] ?? record.targetType}</p>
 </>
 ),
 },
 { key: 'owner', header: 'Owner', render: record => userLabel(record.ownerUserId, tenant) },
 { key: 'status', header: 'Status', render: record => recordBadge(record) },
 { key: 'cadence', header: 'Cadence', render: record => CADENCE_LABELS[record.cadence] ?? record.cadence },
 { key: 'lastReview', header: 'Last review', render: record => <span className="font-mono text-xs">{record.lastReviewedAt ? formatDate(record.lastReviewedAt) : 'Never'}</span> },
 {
 key: 'nextReview', header: 'Next review',
 render: record => (
 <>
 <span className="font-mono text-xs">{formatDate(record.nextReviewAt)}</span>
 {record.overdue && <> <StatusChip tone="critical" label="Overdue" /></>}
 </>
 ),
 },
 { key: 'openEvents', header: 'Open events', numeric: true, render: record => record.openEventCount },
 { key: 'evidence', header: 'Evidence', numeric: true, render: record => record.evidenceCount },
 { key: 'actions', header: 'Actions', render: record => <Button size="sm" variant="outline" onClick={() => void openDetail(record.id)}>Open</Button> },
 ]}
 />
 )}
 </section>

 {detail && tenant && (
 <RecordDetail
 key={`${detail.record.id}-${detail.record.version}`}
 detail={detail}
 tenant={tenant}
 busy={busy}
 setBusy={setBusy}
 onChanged={() => refreshDetail(detail.record.id)}
 onClose={() => setDetail(null)}
 />
 )}

 {createOpen && (
 <CreateRecordDialog
 tenant={tenant}
 onClose={() => setCreateOpen(false)}
 onCreated={async record => { setCreateOpen(false); await load(); await openDetail(record.id); }}
 />
 )}
 </div>
 );
}

function CreateRecordDialog({ tenant, onClose, onCreated }: {
 tenant: TenantContext | null;
 onClose: () => void;
 onCreated: (record: ApiMonitoringRecord) => Promise<void>;
}) {
 const [targetType, setTargetType] = useState<TargetType>('VENDOR');
 const [options, setOptions] = useState<TargetOption[]>([]);
 const [targetId, setTargetId] = useState('');
 const [ownerUserId, setOwnerUserId] = useState(tenant?.userId ?? '');
 const [cadence, setCadence] = useState('MONTHLY');
 const [notes, setNotes] = useState('');
 const [saving, setSaving] = useState(false);

 const loadOptions = async (type: TargetType) => {
 try {
 const loaded = await loadTargetOptions(type);
 setOptions(loaded);
 setTargetId(loaded[0]?.id ?? '');
 } catch (loadError) {
 showToast(apiErrorMessage(loadError), 'error');
 setOptions([]);
 setTargetId('');
 }
 };

 const submit = async () => {
 if (!targetId) { showToast('Choose a target first.', 'error'); return; }
 if (!UUID_PATTERN.test(ownerUserId.trim())) { showToast('Owner must be a user ID (UUID) of an active tenant member.', 'error'); return; }
 setSaving(true);
 try {
 const record = await createRecord({
 targetType,
 targetId,
 ownerUserId: ownerUserId.trim(),
 cadence,
 notes: notes.trim() || null,
 });
 showToast('Monitoring record created.', 'success');
 await onCreated(record);
 } catch (createError) {
 showToast(apiErrorMessage(createError), 'error');
 } finally {
 setSaving(false);
 }
 };

 return (
 <Dialog open onClose={onClose} title="New monitoring record">
 <div className="space-y-4">
 <p className="text-sm text-text-secondary">
 One active record per target. The first review is due one cadence interval after creation.
 </p>
 <div><label className={labelCls} htmlFor="mon-target-type">Target type</label>
 <select id="mon-target-type" className={`${selectCls} w-full`} value={targetType}
 onChange={e => {
 const type = e.target.value as TargetType;
 setTargetType(type);
 void loadOptions(type);
 }}>
 {Object.entries(TARGET_TYPE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></div>
 <div><label className={labelCls} htmlFor="mon-target">Target</label>
 {options.length === 0 ? (
 <Button size="sm" variant="outline" onClick={() => void loadOptions(targetType)}>Load targets</Button>
 ) : (
 <select id="mon-target" className={`${selectCls} w-full`} value={targetId} onChange={e => setTargetId(e.target.value)}>
 {options.map(option => <option key={option.id} value={option.id}>{option.label}</option>)}
 </select>
 )}</div>
 <div><label className={labelCls} htmlFor="mon-cadence">Review cadence</label>
 <select id="mon-cadence" className={`${selectCls} w-full`} value={cadence} onChange={e => setCadence(e.target.value)}>
 {Object.entries(CADENCE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></div>
 <div><label className={labelCls} htmlFor="mon-owner">Owner user ID</label>
 <Input id="mon-owner" value={ownerUserId} onChange={e => setOwnerUserId(e.target.value)} placeholder="Active tenant member UUID" /></div>
 <div><label className={labelCls} htmlFor="mon-notes">Notes (optional)</label>
 <Textarea id="mon-notes" value={notes} onChange={e => setNotes(e.target.value)} /></div>
 <div className="flex justify-end gap-2">
 <Button variant="outline" onClick={onClose}>Cancel</Button>
 <Button onClick={() => void submit()} isLoading={saving} disabled={!targetId}>Create record</Button>
 </div>
 </div>
 </Dialog>
 );
}

function RecordDetail({ detail, tenant, busy, setBusy, onChanged, onClose }: {
 detail: ApiMonitoringDetail;
 tenant: TenantContext;
 busy: boolean;
 setBusy: (busy: boolean) => void;
 onChanged: () => Promise<void>;
 onClose: () => void;
}) {
 const record = detail.record;
 const manager = isManager(tenant);
 const mine = record.ownerUserId === tenant.userId;
 const [ownerUserId, setOwnerUserId] = useState(record.ownerUserId);
 const [cadence, setCadence] = useState<string>(record.cadence);
 const [notes, setNotes] = useState(record.notes ?? '');
 const [reason, setReason] = useState('');
 const [outcome, setOutcome] = useState<ReviewOutcome>('NO_CHANGE');
 const [reviewNotes, setReviewNotes] = useState('');

 const run = async (action: () => Promise<unknown>, success: string) => {
 setBusy(true);
 try {
 await action();
 showToast(success, 'success');
 await onChanged();
 } catch (runError) {
 showToast(apiErrorMessage(runError), 'error');
 } finally {
 setBusy(false);
 }
 };

 const save = () => {
 if (!UUID_PATTERN.test(ownerUserId.trim())) { showToast('Owner must be a user ID (UUID).', 'error'); return; }
 void run(
 () => updateRecord(record.id, {
 expectedVersion: record.version,
 ownerUserId: ownerUserId.trim(),
 cadence,
 notes: notes.trim() || null,
 reason: reason.trim() || null,
 }),
 'Monitoring record saved.',
 );
 };

 return (
 <DetailDrawer open title={record.targetLabel ?? record.targetId} onClose={onClose}>
 <div className="flex items-center justify-between gap-2 mb-4">
 {recordBadge(record)}
 <Button size="sm" variant="ghost" onClick={onClose}>Close</Button>
 </div>
 <MetadataList items={[
 { term: 'Target type', value: TARGET_TYPE_LABELS[record.targetType] ?? record.targetType },
 { term: 'Owner', value: userLabel(record.ownerUserId, tenant) },
 { term: 'Cadence', value: CADENCE_LABELS[record.cadence] ?? record.cadence },
 { term: 'Next review', value: `${formatDate(record.nextReviewAt)}${record.overdue ? ' (overdue)' : ''}` },
 ]} />
 <div className="mt-6">
 <div className="space-y-6">
 <div className="space-y-4">
 <SectionHeading title="Record" />
 <div><label className={labelCls} htmlFor="mon-edit-owner">Owner user ID{manager ? '' : ' (manager reassigns)'}</label>
 <Input id="mon-edit-owner" value={ownerUserId} disabled={!manager} onChange={e => setOwnerUserId(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="mon-edit-cadence">Cadence</label>
 <select id="mon-edit-cadence" className={`${selectCls} w-full`} value={cadence} onChange={e => setCadence(e.target.value)}>
 {Object.entries(CADENCE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></div>
 <div><label className={labelCls} htmlFor="mon-edit-notes">Notes</label>
 <Textarea id="mon-edit-notes" value={notes} onChange={e => setNotes(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="mon-edit-reason">Reason (required for owner or cadence change, pause, close)</label>
 <Input id="mon-edit-reason" value={reason} onChange={e => setReason(e.target.value)} /></div>
 <div className="flex flex-wrap gap-2">
 <Button size="sm" disabled={busy || record.status === 'CLOSED'} onClick={save}>Save</Button>
 {record.status === 'ACTIVE' && (
 <Button size="sm" variant="outline" disabled={busy || !(mine || manager)}
 onClick={() => {
 if (!reason.trim()) { showToast('A reason is required to pause.', 'error'); return; }
 void run(() => pauseRecord(record.id, record.version, reason.trim()), 'Monitoring paused.');
 }}>Pause</Button>
 )}
 {record.status !== 'CLOSED' && (
 <Button size="sm" variant="outline" disabled={busy || !(mine || manager)}
 onClick={() => {
 if (!reason.trim()) { showToast('A reason is required to close.', 'error'); return; }
 void run(() => closeRecord(record.id, record.version, reason.trim()), 'Monitoring closed.');
 }}>Close record</Button>
 )}
 </div>
 {record.status === 'PAUSED' && (
 <p className="text-xs text-text-secondary">Paused records are never overdue and do not generate risk events. Close this record to create a fresh active one for the target.</p>
 )}

 <div className="pt-2"><SectionHeading title="Complete a review" /></div>
 {record.status !== 'ACTIVE' ? (
 <p className="text-sm text-text-secondary">Only an active record can be reviewed.</p>
 ) : (
 <>
 <div><label className={labelCls} htmlFor="mon-review-outcome">Outcome</label>
 <select id="mon-review-outcome" className={`${selectCls} w-full`} value={outcome} onChange={e => setOutcome(e.target.value as ReviewOutcome)}>
 {Object.entries(REVIEW_OUTCOME_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></div>
 <div><label className={labelCls} htmlFor="mon-review-notes">Review notes (optional)</label>
 <Textarea id="mon-review-notes" value={reviewNotes} onChange={e => setReviewNotes(e.target.value)} /></div>
 <Button size="sm" disabled={busy || !(mine || manager)}
 onClick={() => void run(
 () => createReview(record.id, outcome, reviewNotes.trim() || null),
 outcome === 'NO_CHANGE' ? 'Review recorded.' : 'Review recorded; a risk event was raised.',
 )}>Record review</Button>
 <p className="text-xs text-text-secondary">An issue or follow-up outcome raises a risk event. A review never closes existing events.</p>
 </>
 )}
 </div>

 <div className="space-y-4">
 <SectionHeading title="Review history" />
 {detail.reviews.length === 0 && <p className="text-sm text-text-secondary">No reviews yet.</p>}
 {detail.reviews.map(review => (
 <div key={review.id} className="border-b border-border/60 pb-2">
 <p className="text-sm font-medium">{REVIEW_OUTCOME_LABELS[review.outcome] ?? review.outcome}</p>
 <p className="text-xs text-text-secondary">
 <span className="font-mono">{formatInstant(review.reviewedAt)}</span> · {userLabel(review.reviewedByUserId, tenant)}
 </p>
 {review.notes && <p className="text-sm text-text-secondary mt-1">{review.notes}</p>}
 </div>
 ))}

 <div className="pt-2"><SectionHeading title="Related risk events" /></div>
 {detail.relatedEvents.length === 0 && <p className="text-sm text-text-secondary">No risk events for this target yet.</p>}
 {detail.relatedEvents.map(event => (
 <div key={event.id} className="border-b border-border/60 pb-2">
 <p className="text-sm font-medium">{event.title}</p>
 <p className="text-xs text-text-secondary">
 {EVENT_STATUS_LABELS[event.status] ?? event.status} · {event.severity} · <span className="font-mono">{formatInstant(event.detectedAt)}</span>
 </p>
 </div>
 ))}
 </div>
 </div>
 <div className="mt-6">
 <DocumentEvidenceSection targetType="MONITORING_RECORD" targetId={record.id} />
 </div>
 </div>
 </DetailDrawer>
 );
}
