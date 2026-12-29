import { useCallback, useEffect, useState } from 'react';
import { AlertTriangle, Plus } from 'lucide-react';
import { Button, EmptyState } from '../../shared/ui/core';
import { DataTable, DecisionStamp, DetailDrawer, FilterBar, MetadataList, MetricStrip, PageHeader, SectionHeading, StatusChip } from '../../shared/ui/ledger';
import { HeatStrip, Panel } from '../../shared/ui/interiors';
import { Input, Textarea } from '../../shared/ui/forms';
import { Dialog } from '../../shared/ui/Dialog';
import { showToast } from '../../shared/ui/toast';
import type { TenantContext } from '../../shared/api/session';
import { DocumentEvidenceSection } from '../documents/DocumentEvidenceSection';
import type { ApiRiskEvent, ApiRiskEventDetail, EventDecisionType, TargetType } from '../monitoring/api';
import {
 EVENT_DECISION_LABELS,
 EVENT_STATUS_LABELS,
 EVENT_TYPE_LABELS,
 HONEST_NOTICE,
 SEVERITY_LABELS,
 SOURCE_TYPE_LABELS,
 TARGET_TYPE_LABELS,
 apiErrorMessage,
 assignEvent,
 createEvent,
 decideEvent,
 formatInstant,
 isManager,
 loadEventDetail,
 loadEvents,
 loadTargetOptions,
 submitEvent,
 triageEvent,
 updateEvent,
 userLabel,
 type TargetOption,
} from '../monitoring/service';

/**
 * Real Risk Events workspace (M3.14) — server records only, no demo data.
 * Monitoring records track review ownership and cadence. Risk events are
 * generated from supported changes within Validexia or entered by users.
 * External continuous monitoring is not enabled. Manual events are labelled
 * user-reported and are not verified; evidence never proves an event.
 */

const selectCls = 'flex h-10 rounded-full border border-border bg-surface px-4 py-1 text-sm shadow-sm transition-colors hover:border-border-strong';
const labelCls = 'block text-xs font-medium text-text-secondary mb-1';
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const TERMINAL = ['RESOLVED', 'ACCEPTED', 'FALSE_POSITIVE'];

function severityBadge(severity: string) {
 const tone = severity === 'CRITICAL' ? 'critical'
 : severity === 'HIGH' ? 'high'
 : severity === 'MEDIUM' ? 'moderate'
 : severity === 'LOW' ? 'low' : 'moderate';
 return <StatusChip tone={tone} label={SEVERITY_LABELS[severity] ?? severity} />;
}

function eventBadge(event: ApiRiskEvent) {
 const tone = event.status === 'RESOLVED' ? 'low'
 : event.status === 'ACCEPTED' ? 'moderate'
 : event.status === 'FALSE_POSITIVE' ? 'neutral'
 : event.status === 'NEW' ? 'critical' : 'info';
 return <StatusChip tone={tone} label={EVENT_STATUS_LABELS[event.status] ?? event.status} />;
}

export function RiskEventsWorkspace() {
 const [events, setEvents] = useState<ApiRiskEvent[] | null>(null);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [error, setError] = useState<string | null>(null);
 const [busy, setBusy] = useState(false);
 const [statusFilter, setStatusFilter] = useState('');
 const [severityFilter, setSeverityFilter] = useState('');
 const [typeFilter, setTypeFilter] = useState('');
 const [sourceFilter, setSourceFilter] = useState('');
 const [targetTypeFilter, setTargetTypeFilter] = useState('');
 const [ownerFilter, setOwnerFilter] = useState('');
 const [detail, setDetail] = useState<ApiRiskEventDetail | null>(null);
 const [createOpen, setCreateOpen] = useState(false);

 const load = useCallback(async () => {
 try {
 const result = await loadEvents({
 status: statusFilter || undefined,
 severity: severityFilter || undefined,
 eventType: typeFilter || undefined,
 sourceType: sourceFilter || undefined,
 targetType: targetTypeFilter || undefined,
 ownerUserId: ownerFilter.trim() || undefined,
 });
 setEvents(result.events);
 setTenant(result.tenant);
 setError(null);
 } catch (loadError) {
 setError(apiErrorMessage(loadError));
 setEvents([]);
 }
 }, [statusFilter, severityFilter, typeFilter, sourceFilter, targetTypeFilter, ownerFilter]);

 useEffect(() => { void load(); }, [load]);

 const openDetail = useCallback(async (riskEventId: string) => {
 try {
 setDetail(await loadEventDetail(riskEventId));
 } catch (loadError) {
 showToast(apiErrorMessage(loadError), 'error');
 }
 }, []);

 const refreshDetail = useCallback(async (riskEventId: string) => {
 await openDetail(riskEventId);
 await load();
 }, [openDetail, load]);

 const openCount = (events ?? []).filter(event => !TERMINAL.includes(event.status)).length;
 const unassessed = (events ?? []).filter(event => event.severity === 'UNASSESSED' && !TERMINAL.includes(event.status)).length;

 return (
 <div className="space-y-6">
 <PageHeader
 reference="Risk Operations"
 title="Risk Events"
 description={HONEST_NOTICE}
 actions={<Button onClick={() => setCreateOpen(true)}><Plus aria-hidden="true" size={16} strokeWidth={1.5} className="mr-1.5" /> Report event</Button>}
 />

 <MetricStrip ariaLabel="Risk events summary" items={[
 { label: 'Events shown', value: events?.length ?? '—', detail: 'matching filters' },
 { label: 'Open', value: openCount, detail: `of ${events?.length ?? 0} shown`, tone: openCount > 0 ? 'warning' : 'default' },
 { label: 'Unassessed severity', value: unassessed, detail: 'open events shown' },
 { label: 'Your role', value: <span className="capitalize text-base">{tenant?.role ?? '—'}</span> },
 ]} />

 {events !== null && events.length > 0 && (
 <Panel kicker="Severity at a glance" title={unassessed > 0 ? `${unassessed} open event${unassessed === 1 ? '' : 's'} unassessed` : 'Every open event assessed'} description="One cell per event shown, labelled with its recorded severity. Unassessed is shown as unassessed — never as low.">
 <HeatStrip
 ariaLabel={`Risk event severities: ${events.map(e => SEVERITY_LABELS[e.severity] ?? e.severity).join(', ')}`}
 cells={events.map(e => ({
 label: SEVERITY_LABELS[e.severity] ?? e.severity,
 tone: e.severity === 'CRITICAL' || e.severity === 'HIGH' ? 'bad' as const : e.severity === 'MEDIUM' ? 'warn' as const : e.severity === 'LOW' ? 'ok' as const : 'none' as const,
 title: `${EVENT_TYPE_LABELS[e.eventType] ?? e.eventType} — ${SEVERITY_LABELS[e.severity] ?? e.severity}, ${EVENT_STATUS_LABELS[e.status] ?? e.status}`,
 }))}
 />
 </Panel>
 )}

 <section>
 <SectionHeading title="Portfolio" count={events?.length} />
 <FilterBar
 chips={[
 ...(statusFilter ? [{ label: `Status: ${EVENT_STATUS_LABELS[statusFilter] ?? statusFilter}`, onRemove: () => setStatusFilter('') }] : []),
 ...(severityFilter ? [{ label: `Severity: ${SEVERITY_LABELS[severityFilter] ?? severityFilter}`, onRemove: () => setSeverityFilter('') }] : []),
 ...(typeFilter ? [{ label: `Type: ${EVENT_TYPE_LABELS[typeFilter] ?? typeFilter}`, onRemove: () => setTypeFilter('') }] : []),
 ...(sourceFilter ? [{ label: `Source: ${SOURCE_TYPE_LABELS[sourceFilter] ?? sourceFilter}`, onRemove: () => setSourceFilter('') }] : []),
 ...(targetTypeFilter ? [{ label: `Target type: ${TARGET_TYPE_LABELS[targetTypeFilter] ?? targetTypeFilter}`, onRemove: () => setTargetTypeFilter('') }] : []),
 ...(ownerFilter ? [{ label: 'Owner: Mine', onRemove: () => setOwnerFilter('') }] : []),
 ]}
 onClearAll={() => { setStatusFilter(''); setSeverityFilter(''); setTypeFilter(''); setSourceFilter(''); setTargetTypeFilter(''); setOwnerFilter(''); }}
 >
 <label className="text-xs text-text-secondary">Status
 <select aria-label="Status filter" className={`${selectCls} mt-1`} value={statusFilter} onChange={e => setStatusFilter(e.target.value)}>
 <option value="">All statuses</option>
 {Object.entries(EVENT_STATUS_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Severity
 <select aria-label="Severity filter" className={`${selectCls} mt-1`} value={severityFilter} onChange={e => setSeverityFilter(e.target.value)}>
 <option value="">All severities</option>
 {Object.entries(SEVERITY_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Type
 <select aria-label="Type filter" className={`${selectCls} mt-1`} value={typeFilter} onChange={e => setTypeFilter(e.target.value)}>
 <option value="">All types</option>
 {Object.entries(EVENT_TYPE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Source
 <select aria-label="Source filter" className={`${selectCls} mt-1`} value={sourceFilter} onChange={e => setSourceFilter(e.target.value)}>
 <option value="">All sources</option>
 {Object.entries(SOURCE_TYPE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Target type
 <select aria-label="Target type filter" className={`${selectCls} mt-1`} value={targetTypeFilter} onChange={e => setTargetTypeFilter(e.target.value)}>
 <option value="">All target types</option>
 {Object.entries(TARGET_TYPE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Owner
 <select aria-label="Owner filter" className={`${selectCls} mt-1`} value={ownerFilter} onChange={e => setOwnerFilter(e.target.value)}>
 <option value="">All owners</option>
 {tenant && <option value={tenant.userId}>Mine</option>}
 </select></label>
 </FilterBar>

 {events !== null && events.length === 0 && !error && (
 <EmptyState icon={AlertTriangle} title="No risk events"
 description="Risk events appear when a supported change happens to an actively monitored target, or when a user reports one."
 whatItIs="Generated events come only from supported changes within Validexia. Manual events are user-reported observations, not verified facts."
 whyItsEmpty="No event matches the current filters, or none has been generated or reported yet."
 actionLabel="Report event" onAction={() => setCreateOpen(true)} />
 )}
 {!(events !== null && events.length === 0 && !error) && (
 <DataTable
 caption="Risk events register"
 rows={events ?? []}
 rowKey={event => event.id}
 state={events === null ? 'loading' : error ? 'error' : 'ready'}
 errorMessage={error ?? undefined}
 columns={[
 {
 key: 'event', header: 'Event',
 render: event => (
 <>
 <p className="font-medium text-text-primary m-0">{event.title}</p>
 <p className="text-xs text-text-secondary m-0">
 {EVENT_TYPE_LABELS[event.eventType] ?? event.eventType}
 {event.findingTitle ? ` · finding: ${event.findingTitle}` : ''}
 {event.remediationTitle ? ` · remediation: ${event.remediationTitle}` : ''}
 </p>
 </>
 ),
 },
 { key: 'severity', header: 'Severity', render: event => severityBadge(event.severity) },
 { key: 'source', header: 'Source', render: event => SOURCE_TYPE_LABELS[event.sourceType] ?? event.sourceType },
 {
 key: 'target', header: 'Target',
 render: event => (
 <>
 {event.targetLabel
 ? <p className="m-0">{event.targetLabel}</p>
 : <p className="font-mono text-xs m-0">{event.targetId.slice(0, 8)}</p>}
 <p className="text-xs text-text-secondary m-0">{TARGET_TYPE_LABELS[event.targetType] ?? event.targetType}</p>
 </>
 ),
 },
 { key: 'owner', header: 'Owner', render: event => userLabel(event.ownerUserId, tenant) },
 { key: 'status', header: 'Status', render: event => eventBadge(event) },
 { key: 'detected', header: 'Detected', render: event => <span className="font-mono text-xs whitespace-nowrap">{formatInstant(event.detectedAt)}</span> },
 { key: 'evidence', header: 'Evidence', numeric: true, render: event => event.evidenceCount },
 { key: 'actions', header: 'Actions', render: event => <Button size="sm" variant="outline" onClick={() => void openDetail(event.id)}>Open</Button> },
 ]}
 />
 )}
 </section>

 {detail && tenant && (
 <EventDetail
 key={`${detail.event.id}-${detail.event.version}`}
 detail={detail}
 tenant={tenant}
 busy={busy}
 setBusy={setBusy}
 onChanged={() => refreshDetail(detail.event.id)}
 onClose={() => setDetail(null)}
 />
 )}

 {createOpen && (
 <CreateEventDialog
 onClose={() => setCreateOpen(false)}
 onCreated={async event => { setCreateOpen(false); await load(); await openDetail(event.id); }}
 />
 )}
 </div>
 );
}

function CreateEventDialog({ onClose, onCreated }: {
 onClose: () => void;
 onCreated: (event: ApiRiskEvent) => Promise<void>;
}) {
 const [title, setTitle] = useState('');
 const [description, setDescription] = useState('');
 const [eventType, setEventType] = useState('EXTERNAL_OBSERVATION');
 const [severity, setSeverity] = useState('UNASSESSED');
 const [targetType, setTargetType] = useState<TargetType>('VENDOR');
 const [options, setOptions] = useState<TargetOption[]>([]);
 const [targetId, setTargetId] = useState('');
 const [observedDate, setObservedDate] = useState('');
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
 if (!title.trim()) { showToast('A title is required.', 'error'); return; }
 if (!targetId) { showToast('Choose a target first.', 'error'); return; }
 setSaving(true);
 try {
 const event = await createEvent({
 title: title.trim(),
 description: description.trim() || null,
 eventType,
 severity,
 targetType,
 targetId,
 monitoringId: null,
 findingId: null,
 remediationPlanId: null,
 observedAt: observedDate ? new Date(`${observedDate}T00:00:00`).toISOString() : null,
 });
 showToast('Risk event reported. It is labelled user-reported, not verified.', 'success');
 await onCreated(event);
 } catch (createError) {
 showToast(apiErrorMessage(createError), 'error');
 } finally {
 setSaving(false);
 }
 };

 return (
 <Dialog open onClose={onClose} title="Report a risk event">
 <div className="space-y-4">
 <p className="text-sm text-text-secondary">
 Manual events are user-reported observations. You are recorded as the reporter; the event is
 not verified and cannot be presented as generated by Validexia.
 </p>
 <div><label className={labelCls} htmlFor="evt-title">Title</label>
 <Input id="evt-title" value={title} onChange={e => setTitle(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="evt-desc">Description (optional)</label>
 <Textarea id="evt-desc" value={description} onChange={e => setDescription(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="evt-type">Type</label>
 <select id="evt-type" className={`${selectCls} w-full`} value={eventType} onChange={e => setEventType(e.target.value)}>
 <option value="EXTERNAL_OBSERVATION">External observation (user-reported)</option>
 <option value="OTHER">Other (user-reported)</option>
 </select></div>
 <div><label className={labelCls} htmlFor="evt-severity">Severity</label>
 <select id="evt-severity" className={`${selectCls} w-full`} value={severity} onChange={e => setSeverity(e.target.value)}>
 {Object.entries(SEVERITY_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></div>
 <div><label className={labelCls} htmlFor="evt-target-type">Target type</label>
 <select id="evt-target-type" className={`${selectCls} w-full`} value={targetType}
 onChange={e => {
 const type = e.target.value as TargetType;
 setTargetType(type);
 void loadOptions(type);
 }}>
 {Object.entries(TARGET_TYPE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></div>
 <div><label className={labelCls} htmlFor="evt-target">Target</label>
 {options.length === 0 ? (
 <Button size="sm" variant="outline" onClick={() => void loadOptions(targetType)}>Load targets</Button>
 ) : (
 <select id="evt-target" className={`${selectCls} w-full`} value={targetId} onChange={e => setTargetId(e.target.value)}>
 {options.map(option => <option key={option.id} value={option.id}>{option.label}</option>)}
 </select>
 )}</div>
 <div><label className={labelCls} htmlFor="evt-observed">Observed date (optional)</label>
 <Input id="evt-observed" type="date" value={observedDate} onChange={e => setObservedDate(e.target.value)} /></div>
 <div className="flex justify-end gap-2">
 <Button variant="outline" onClick={onClose}>Cancel</Button>
 <Button onClick={() => void submit()} isLoading={saving} disabled={!targetId}>Report event</Button>
 </div>
 </div>
 </Dialog>
 );
}

function EventDetail({ detail, tenant, busy, setBusy, onChanged, onClose }: {
 detail: ApiRiskEventDetail;
 tenant: TenantContext;
 busy: boolean;
 setBusy: (busy: boolean) => void;
 onChanged: () => Promise<void>;
 onClose: () => void;
}) {
 const event = detail.event;
 const manager = isManager(tenant);
 const terminal = TERMINAL.includes(event.status);
 const mine = event.ownerUserId === tenant.userId;
 const selfBlocked =
 event.reporterUserId === tenant.userId
 || event.submittedByUserId === tenant.userId
 || event.ownerUserId === tenant.userId;
 const [title, setTitle] = useState(event.title);
 const [description, setDescription] = useState(event.description ?? '');
 const [severity, setSeverity] = useState<string>(event.severity);
 const [notes, setNotes] = useState(event.notes ?? '');
 const [reason, setReason] = useState('');
 const [assignOwner, setAssignOwner] = useState(event.ownerUserId ?? '');
 const [decisionType, setDecisionType] = useState<EventDecisionType>('RESOLVE');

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
 if (!title.trim()) { showToast('A title is required.', 'error'); return; }
 void run(
 () => updateEvent(event.id, {
 expectedVersion: event.version,
 title: title.trim(),
 description: description.trim() || null,
 severity,
 notes: notes.trim() || null,
 reason: reason.trim() || null,
 }),
 'Risk event saved.',
 );
 };

 const assign = () => {
 if (!reason.trim()) { showToast('A reason is required to assign.', 'error'); return; }
 if (assignOwner.trim() && !UUID_PATTERN.test(assignOwner.trim())) {
 showToast('Owner must be a user ID (UUID), or blank to unassign.', 'error');
 return;
 }
 void run(
 () => assignEvent(event.id, event.version, assignOwner.trim() || null, reason.trim()),
 'Risk event owner updated.',
 );
 };

 const decide = () => {
 if (!reason.trim()) { showToast('A reason is required for every decision.', 'error'); return; }
 void run(
 () => decideEvent(event.id, event.version, terminal ? 'REOPEN' : decisionType, reason.trim()),
 'Decision recorded.',
 );
 };

 return (
 <DetailDrawer open title={event.title} onClose={onClose}>
 <div className="flex flex-wrap items-center justify-between gap-2 mb-4">
 <div className="flex items-center gap-2">
 {severityBadge(event.severity)}
 {eventBadge(event)}
 </div>
 <Button size="sm" variant="ghost" onClick={onClose}>Close</Button>
 </div>
 <MetadataList items={[
 { term: 'Type', value: EVENT_TYPE_LABELS[event.eventType] ?? event.eventType },
 { term: 'Source', value: SOURCE_TYPE_LABELS[event.sourceType] ?? event.sourceType },
 ...(event.sourceAction ? [{ term: 'Source action', value: event.sourceAction }] : []),
 ...(event.reporterUserId ? [{ term: 'Reported by', value: userLabel(event.reporterUserId, tenant) }] : []),
 { term: 'Target', value: `${event.targetLabel ?? event.targetId} (${TARGET_TYPE_LABELS[event.targetType] ?? event.targetType})` },
 ...(event.findingTitle ? [{ term: 'Linked finding', value: event.findingTitle }] : []),
 ...(event.remediationTitle ? [{ term: 'Linked remediation', value: event.remediationTitle }] : []),
 { term: 'Detected', value: <span className="font-mono text-xs">{formatInstant(event.detectedAt)}</span> },
 ...(event.observedAt ? [{ term: 'Observed', value: <span className="font-mono text-xs">{formatInstant(event.observedAt)}</span> }] : []),
 { term: 'Owner', value: userLabel(event.ownerUserId, tenant) },
 ...(event.submittedByUserId ? [{ term: 'Submitted by', value: `${userLabel(event.submittedByUserId, tenant)} (submission ${event.submissionVersion})` }] : []),
 ]} />
 <div className="mt-6">
 <div className="space-y-6">
 <div className="space-y-4">
 <SectionHeading title="Event" />
 <div><label className={labelCls} htmlFor="evt-edit-title">Title</label>
 <Input id="evt-edit-title" value={title} onChange={e => setTitle(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="evt-edit-desc">Description</label>
 <Textarea id="evt-edit-desc" value={description} onChange={e => setDescription(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="evt-edit-severity">Severity</label>
 <select id="evt-edit-severity" className={`${selectCls} w-full`} value={severity} onChange={e => setSeverity(e.target.value)}>
 {Object.entries(SEVERITY_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></div>
 <div><label className={labelCls} htmlFor="evt-edit-notes">Notes</label>
 <Textarea id="evt-edit-notes" value={notes} onChange={e => setNotes(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="evt-reason">Reason (severity change, assignment, decision)</label>
 <Input id="evt-reason" value={reason} onChange={e => setReason(e.target.value)} /></div>
 <div className="flex flex-wrap gap-2">
 <Button size="sm" disabled={busy || terminal} onClick={save}>Save</Button>
 {event.status === 'NEW' && (
 <Button size="sm" variant="outline" disabled={busy || !(mine || manager)}
 onClick={() => void run(() => triageEvent(event.id, event.version), 'Event triaged.')}>Triage</Button>
 )}
 {(event.status === 'TRIAGED' || event.status === 'IN_REVIEW') && !event.submittedByUserId && (
 <Button size="sm" variant="outline" disabled={busy || !(mine || manager)}
 onClick={() => void run(() => submitEvent(event.id, event.version), 'Submitted for decision.')}>
 Submit for decision
 </Button>
 )}
 </div>
 {event.submittedByUserId && (
 <p className="text-xs text-text-secondary">
 A submission is pending. Editing, reassigning, changing severity, or changing evidence clears
 it and requires resubmission.
 </p>
 )}

 <div className="pt-2"><SectionHeading title="Assignment" /></div>
 <div><label className={labelCls} htmlFor="evt-assign-owner">Owner user ID (blank unassigns; manager only)</label>
 <Input id="evt-assign-owner" value={assignOwner} disabled={!manager} onChange={e => setAssignOwner(e.target.value)} /></div>
 <Button size="sm" variant="outline" disabled={busy || terminal || !manager} onClick={assign}>Assign</Button>

 <div className="pt-2"><SectionHeading title="Decision" /></div>
 {!manager && <p className="text-sm text-text-secondary">Final decisions require an owner or admin role.</p>}
 {manager && selfBlocked && !terminal && (
 <p className="text-sm text-text-secondary">
 You reported, submitted, or own this event, so you cannot decide it. Another owner or admin
 must decide — self-decision is blocked by the server.
 </p>
 )}
 {manager && (
 <>
 <div><label className={labelCls} htmlFor="evt-decision">Decision</label>
 <select id="evt-decision" className={`${selectCls} w-full`} value={decisionType}
 onChange={e => setDecisionType(e.target.value as EventDecisionType)}>
 {terminal
 ? <option value="REOPEN">Reopen</option>
 : <>
 <option value="RESOLVE">Resolve</option>
 <option value="ACCEPT_RISK">Accept risk</option>
 <option value="FALSE_POSITIVE">False positive</option>
 </>}
 </select></div>
 <Button size="sm" disabled={busy || (!terminal && (selfBlocked || !event.submittedByUserId))} onClick={decide}>
 Record decision
 </Button>
 {!terminal && !event.submittedByUserId && (
 <p className="text-xs text-text-secondary">A pending submission is required before a final decision.</p>
 )}
 <p className="text-xs text-text-secondary">
 Closing or accepting this event never closes a linked remediation plan or finding.
 </p>
 </>
 )}
 </div>

 <div className="space-y-4">
 <SectionHeading title="Decision history" />
 {detail.decisions.length === 0 && <p className="text-sm text-text-secondary">No decisions yet.</p>}
 {detail.decisions.map(decision => (
 <div key={decision.id} className="border-b border-border/60 pb-2">
 <DecisionStamp
 label={EVENT_DECISION_LABELS[decision.decisionType] ?? decision.decisionType}
 tone={decision.decisionType === 'RESOLVE' || decision.decisionType === 'ACCEPT_RISK' ? 'approved' : decision.decisionType === 'REOPEN' ? 'pending' : 'neutral'}
 />
 <p className="text-xs text-text-secondary mt-1.5">
 <span className="font-mono">{formatInstant(decision.decidedAt)}</span> · {userLabel(decision.decidedByUserId, tenant)}
 {' · from '}{EVENT_STATUS_LABELS[decision.previousStatus] ?? decision.previousStatus}
 {' · submission '}{decision.submissionVersion}
 </p>
 <p className="text-sm text-text-secondary mt-1">{decision.reason}</p>
 </div>
 ))}
 </div>
 </div>
 <div className="mt-6">
 <DocumentEvidenceSection targetType="RISK_EVENT" targetId={event.id} />
 </div>
 </div>
 </DetailDrawer>
 );
}
