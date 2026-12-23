import { useCallback, useEffect, useState } from 'react';
import { AlertTriangle, CheckCircle2, Clock, FileText, Plus, ShieldCheck, Wrench } from 'lucide-react';
import { Button, Card, CardContent, CardHeader, CardTitle, EmptyState, Eyebrow, StatusBadge } from '../../shared/ui/core';
import { Input, Textarea } from '../../shared/ui/forms';
import { Dialog } from '../../shared/ui/Dialog';
import { showToast } from '../../shared/ui/toast';
import type { TenantContext } from '../../shared/api/session';
import { DocumentEvidenceSection } from '../documents/DocumentEvidenceSection';
import type { ApiAction, ApiEligibleFinding, ApiPlan, ApiPlanDetail, DecisionType } from './api';
import {
 ACTION_STATUS_LABELS,
 DECISION_LABELS,
 PLAN_STATUS_LABELS,
 apiErrorMessage,
 createAction,
 createPlan,
 decidePlan,
 formatDate,
 formatInstant,
 isManager,
 loadEligibleFindings,
 loadPlanDetail,
 loadPlans,
 submitPlan,
 updateAction,
 updatePlan,
 userLabel,
} from './service';

/**
 * Real Remediation workspace (M3.13) — server records only, no demo data.
 * A plan remediates one APPROVED finding; completed actions never auto-close
 * it. Submit, close, accept-risk, reject, and reopen are separate human
 * actions; decisions require an independent owner/admin reviewer and the
 * server blocks self-decision. Evidence links through the documents API and
 * never proves resolution.
 */

const selectCls = 'flex h-9 rounded-md border border-border-strong bg-surface px-3 py-1 text-body shadow-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';
const labelCls = 'block text-xs font-medium text-text-secondary mb-1';
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function severityBadge(severity: string) {
 const status = severity === 'Critical' ? 'critical' : severity === 'High' ? 'high' : severity === 'Medium' ? 'moderate' : 'low';
 return <StatusBadge status={status} label={severity} />;
}

function planStatusBadge(plan: ApiPlan) {
 const status = plan.status === 'CLOSED' ? 'success'
 : plan.status === 'RISK_ACCEPTED' ? 'warning'
 : plan.status === 'SUBMITTED_FOR_REVIEW' ? 'info'
 : plan.overdue ? 'critical' : 'moderate';
 return <StatusBadge status={status} label={PLAN_STATUS_LABELS[plan.status] ?? plan.status} />;
}

export function RemediationWorkspace() {
 const [plans, setPlans] = useState<ApiPlan[] | null>(null);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [error, setError] = useState<string | null>(null);
 const [busy, setBusy] = useState(false);
 const [statusFilter, setStatusFilter] = useState('');
 const [severityFilter, setSeverityFilter] = useState('');
 const [ownerFilter, setOwnerFilter] = useState('');
 const [overdueFilter, setOverdueFilter] = useState('');
 const [dueBefore, setDueBefore] = useState('');
 const [detail, setDetail] = useState<ApiPlanDetail | null>(null);
 const [createOpen, setCreateOpen] = useState(false);
 const [eligible, setEligible] = useState<ApiEligibleFinding[]>([]);

 const load = useCallback(async () => {
 try {
 const result = await loadPlans({
 status: statusFilter || undefined,
 severity: severityFilter || undefined,
 ownerUserId: ownerFilter.trim() || undefined,
 dueBefore: dueBefore || undefined,
 overdue: overdueFilter === '' ? undefined : overdueFilter === 'true',
 });
 setPlans(result.plans);
 setTenant(result.tenant);
 setError(null);
 } catch (loadError) {
 setError(apiErrorMessage(loadError));
 setPlans([]);
 }
 }, [statusFilter, severityFilter, ownerFilter, overdueFilter, dueBefore]);

 useEffect(() => { void load(); }, [load]);

 const openDetail = useCallback(async (planId: string) => {
 try {
 setDetail(await loadPlanDetail(planId));
 } catch (loadError) {
 showToast(apiErrorMessage(loadError), 'error');
 }
 }, []);

 const refreshDetail = useCallback(async (planId: string) => {
 await openDetail(planId);
 await load();
 }, [openDetail, load]);

 const openCreate = async () => {
 try {
 setEligible(await loadEligibleFindings());
 setCreateOpen(true);
 } catch (loadError) {
 showToast(apiErrorMessage(loadError), 'error');
 }
 };

 const pendingReview = (plans ?? []).filter(plan => plan.status === 'SUBMITTED_FOR_REVIEW').length;
 const overdueCount = (plans ?? []).filter(plan => plan.overdue).length;

 return (
 <div className="space-y-6">
 <div className="flex flex-wrap items-start justify-between gap-4">
 <div>
 <Eyebrow>Risk Operations</Eyebrow>
 <h2 className="text-2xl font-semibold text-text-primary mt-1">Remediation</h2>
 <p className="text-sm text-text-secondary mt-1 max-w-2xl">
 Plans for approved findings, tracked to an independent human decision. Completed actions
 never close a plan by themselves, and linked evidence never proves resolution.
 </p>
 </div>
 <Button onClick={() => void openCreate()}><Plus size={14} className="mr-1.5" /> New plan</Button>
 </div>

 <div className="grid grid-cols-2 md:grid-cols-4 gap-4">
 <Card><CardContent className="py-4"><p className="text-xs text-text-secondary">Plans shown</p><p className="text-2xl font-semibold">{plans?.length ?? '—'}</p></CardContent></Card>
 <Card><CardContent className="py-4"><p className="text-xs text-text-secondary">Pending review</p><p className="text-2xl font-semibold">{pendingReview}</p></CardContent></Card>
 <Card><CardContent className="py-4"><p className="text-xs text-text-secondary">Overdue</p><p className="text-2xl font-semibold">{overdueCount}</p></CardContent></Card>
 <Card><CardContent className="py-4"><p className="text-xs text-text-secondary">Your role</p><p className="text-2xl font-semibold capitalize">{tenant?.role ?? '—'}</p></CardContent></Card>
 </div>

 <Card>
 <CardHeader><CardTitle>Portfolio</CardTitle></CardHeader>
 <CardContent>
 <div className="flex flex-wrap gap-3 mb-4">
 <label className="text-xs text-text-secondary">Status
 <select aria-label="Status filter" className={`${selectCls} mt-1`} value={statusFilter} onChange={e => setStatusFilter(e.target.value)}>
 <option value="">All statuses</option>
 {Object.entries(PLAN_STATUS_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Severity
 <select aria-label="Severity filter" className={`${selectCls} mt-1`} value={severityFilter} onChange={e => setSeverityFilter(e.target.value)}>
 <option value="">All severities</option>
 {['Critical', 'High', 'Medium', 'Low'].map(value => <option key={value} value={value}>{value}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Owner
 <select aria-label="Owner filter" className={`${selectCls} mt-1`} value={ownerFilter} onChange={e => setOwnerFilter(e.target.value)}>
 <option value="">All owners</option>
 {tenant && <option value={tenant.userId}>Mine</option>}
 </select></label>
 <label className="text-xs text-text-secondary">Due
 <select aria-label="Overdue filter" className={`${selectCls} mt-1`} value={overdueFilter} onChange={e => setOverdueFilter(e.target.value)}>
 <option value="">Any due state</option>
 <option value="true">Overdue only</option>
 <option value="false">Not overdue</option>
 </select></label>
 <label className="text-xs text-text-secondary">Due on/before
 <input aria-label="Due before" type="date" className={`${selectCls} mt-1`} value={dueBefore} onChange={e => setDueBefore(e.target.value)} /></label>
 </div>

 {error && <p className="text-sm text-risk-critical mb-4">{error}</p>}
 {plans === null && <p className="text-sm text-text-secondary">Loading remediation plans…</p>}
 {plans !== null && plans.length === 0 && !error && (
 <EmptyState icon={Wrench} title="No remediation plans"
 description="Create a plan for an approved finding to start tracking remediation to a human decision."
 whatItIs="Remediation plans track approved findings to closure, risk acceptance, or reopening."
 whyItsEmpty="No plan matches the current filters, or none has been created yet."
 actionLabel="New plan" onAction={() => void openCreate()} />
 )}
 {plans !== null && plans.length > 0 && (
 <div className="overflow-x-auto">
 <table className="w-full text-sm">
 <thead><tr className="text-left text-xs text-text-secondary border-b border-border">
 <th className="py-2 pr-3">Plan / finding</th><th className="py-2 pr-3">Severity</th>
 <th className="py-2 pr-3">Owner</th><th className="py-2 pr-3">Due</th>
 <th className="py-2 pr-3">Status</th><th className="py-2 pr-3">Actions</th>
 <th className="py-2 pr-3">Evidence</th><th className="py-2" />
 </tr></thead>
 <tbody>
 {plans.map(plan => (
 <tr key={plan.id} className="border-b border-border/60 hover:bg-surface-hover/40">
 <td className="py-3 pr-3">
 <p className="font-medium text-text-primary">{plan.title}</p>
 <p className="text-xs text-text-secondary">{plan.findingTitle} · assessment {plan.assessmentId.slice(0, 8)}…</p>
 </td>
 <td className="py-3 pr-3">{severityBadge(plan.severity)}</td>
 <td className="py-3 pr-3">{userLabel(plan.ownerUserId, tenant)}</td>
 <td className="py-3 pr-3">
 {formatDate(plan.dueDate)}
 {plan.overdue && <span className="ml-2 text-xs font-medium text-risk-critical">Overdue</span>}
 </td>
 <td className="py-3 pr-3">{planStatusBadge(plan)}</td>
 <td className="py-3 pr-3">{plan.actionCompleted}/{plan.actionTotal} done{plan.actionBlocked > 0 ? ` · ${plan.actionBlocked} blocked` : ''}</td>
 <td className="py-3 pr-3">{plan.evidenceCount}</td>
 <td className="py-3"><Button size="sm" variant="outline" onClick={() => void openDetail(plan.id)}>Open</Button></td>
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 )}
 </CardContent>
 </Card>

 {detail && tenant && (
 <PlanDetail
 key={`${detail.plan.id}-${detail.plan.version}`}
 detail={detail}
 tenant={tenant}
 busy={busy}
 setBusy={setBusy}
 onChanged={() => refreshDetail(detail.plan.id)}
 onClose={() => setDetail(null)}
 />
 )}

 <CreatePlanDialog
 open={createOpen}
 eligible={eligible}
 tenant={tenant}
 onClose={() => setCreateOpen(false)}
 onCreated={async plan => { setCreateOpen(false); await load(); await openDetail(plan.id); }}
 />
 </div>
 );
}

function CreatePlanDialog({ open, eligible, tenant, onClose, onCreated }: {
 open: boolean;
 eligible: ApiEligibleFinding[];
 tenant: TenantContext | null;
 onClose: () => void;
 onCreated: (plan: ApiPlan) => Promise<void>;
}) {
 const available = eligible.filter(finding => !finding.hasActivePlan);
 const [findingId, setFindingId] = useState('');
 const [title, setTitle] = useState('');
 const [description, setDescription] = useState('');
 const [ownerUserId, setOwnerUserId] = useState('');
 const [dueDate, setDueDate] = useState('');
 const [saving, setSaving] = useState(false);

 useEffect(() => {
 if (open) {
 const first = eligible.find(finding => !finding.hasActivePlan);
 setFindingId(first?.findingId ?? '');
 setTitle(first ? `Remediate: ${first.title}` : '');
 setOwnerUserId(tenant?.userId ?? '');
 }
 }, [open, eligible, tenant]);

 const submit = async () => {
 if (!findingId) { showToast('Choose an approved finding first.', 'error'); return; }
 if (!title.trim()) { showToast('A plan title is required.', 'error'); return; }
 if (!UUID_PATTERN.test(ownerUserId.trim())) { showToast('Owner must be a user ID (UUID) of an active tenant member.', 'error'); return; }
 setSaving(true);
 try {
 const plan = await createPlan({
 findingId,
 title: title.trim(),
 description: description.trim() || null,
 ownerUserId: ownerUserId.trim(),
 dueDate: dueDate || null,
 });
 showToast('Remediation plan created.', 'success');
 await onCreated(plan);
 } catch (createError) {
 showToast(apiErrorMessage(createError), 'error');
 } finally {
 setSaving(false);
 }
 };

 return (
 <Dialog open={open} onClose={onClose} title="New remediation plan">
 <div className="space-y-4">
 <p className="text-sm text-text-secondary">
 Only approved findings can have a plan, and only one active plan per finding.
 Pending or rejected findings never appear here.
 </p>
 {available.length === 0 ? (
 <p className="text-sm text-text-secondary">
 No approved finding is waiting for a plan. Approve a finding in Assessments first, or every
 approved finding already has an active plan.
 </p>
 ) : (
 <>
 <div><label className={labelCls} htmlFor="rem-finding">Approved finding</label>
 <select id="rem-finding" className={`${selectCls} w-full`} value={findingId}
 onChange={e => {
 setFindingId(e.target.value);
 const finding = available.find(item => item.findingId === e.target.value);
 if (finding) setTitle(`Remediate: ${finding.title}`);
 }}>
 {available.map(finding => (
 <option key={finding.findingId} value={finding.findingId}>
 {finding.title} — {finding.severity}
 </option>
 ))}
 </select></div>
 <div><label className={labelCls} htmlFor="rem-title">Plan title</label>
 <Input id="rem-title" value={title} onChange={e => setTitle(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="rem-desc">Description</label>
 <Textarea id="rem-desc" value={description} onChange={e => setDescription(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="rem-owner">Owner user ID</label>
 <Input id="rem-owner" value={ownerUserId} onChange={e => setOwnerUserId(e.target.value)} placeholder="Active tenant member UUID" /></div>
 <div><label className={labelCls} htmlFor="rem-due">Due date (optional)</label>
 <Input id="rem-due" type="date" value={dueDate} onChange={e => setDueDate(e.target.value)} /></div>
 </>
 )}
 <div className="flex justify-end gap-2">
 <Button variant="outline" onClick={onClose}>Cancel</Button>
 <Button onClick={() => void submit()} isLoading={saving} disabled={available.length === 0}>Create plan</Button>
 </div>
 </div>
 </Dialog>
 );
}

function PlanDetail({ detail, tenant, busy, setBusy, onChanged, onClose }: {
 detail: ApiPlanDetail;
 tenant: TenantContext;
 busy: boolean;
 setBusy: (busy: boolean) => void;
 onChanged: () => Promise<void>;
 onClose: () => void;
}) {
 const plan = detail.plan;
 const manager = isManager(tenant);
 const me = tenant.userId;
 const terminal = plan.status === 'CLOSED' || plan.status === 'RISK_ACCEPTED';
 const canEdit = !terminal && (manager || plan.ownerUserId === me || plan.createdByUserId === me);
 const canSubmit = (manager || plan.ownerUserId === me)
 && ['OPEN', 'IN_PROGRESS', 'REOPENED'].includes(plan.status);
 const selfDecision = plan.submittedByUserId === me || plan.ownerUserId === me
 || detail.actions.some(action => action.ownerUserId === me);
 const canDecide = manager && plan.status === 'SUBMITTED_FOR_REVIEW' && !selfDecision;
 const canReopen = manager && terminal;

 const [title, setTitle] = useState(plan.title);
 const [description, setDescription] = useState(plan.description ?? '');
 const [ownerUserId, setOwnerUserId] = useState(plan.ownerUserId);
 const [dueDate, setDueDate] = useState(plan.dueDate ?? '');
 const [status, setStatus] = useState<string>(
 ['OPEN', 'IN_PROGRESS', 'REOPENED'].includes(plan.status) ? plan.status : 'IN_PROGRESS',
 );
 const [reason, setReason] = useState('');
 const [decisionReason, setDecisionReason] = useState('');
 const [actionTitle, setActionTitle] = useState('');
 const [actionOwner, setActionOwner] = useState('');
 const [actionDue, setActionDue] = useState('');

 const run = async (work: () => Promise<unknown>, success: string) => {
 setBusy(true);
 try {
 await work();
 showToast(success, 'success');
 await onChanged();
 } catch (runError) {
 showToast(apiErrorMessage(runError), 'error');
 } finally {
 setBusy(false);
 }
 };

 const savePlan = () => {
 if (!UUID_PATTERN.test(ownerUserId.trim())) {
 showToast('Owner must be a user ID (UUID) of an active tenant member.', 'error');
 return;
 }
 void run(
 () => updatePlan(plan.id, {
 expectedVersion: plan.version,
 title: title.trim(),
 description: description.trim() || null,
 ownerUserId: ownerUserId.trim(),
 dueDate: dueDate || null,
 status,
 reason: reason.trim() || null,
 }),
 'Plan updated.',
 );
 };

 const decide = (decisionType: DecisionType) => {
 if (!decisionReason.trim()) {
 showToast('A reason is required for every decision.', 'error');
 return;
 }
 void run(
 () => decidePlan(plan.id, plan.version, decisionType, decisionReason.trim()),
 `${DECISION_LABELS[decisionType]} recorded.`,
 );
 };

 return (
 <Card>
 <CardHeader>
 <div className="flex flex-wrap items-start justify-between gap-3">
 <div>
 <CardTitle>{plan.title}</CardTitle>
 <p className="text-sm text-text-secondary mt-1">
 Finding: {plan.findingTitle} ({plan.findingStatus}) · assessment {plan.assessmentId.slice(0, 8)}…
 · cycle {plan.cycle} · version {plan.version}
 </p>
 </div>
 <div className="flex items-center gap-2">
 {severityBadge(plan.severity)}
 {planStatusBadge(plan)}
 <Button size="sm" variant="ghost" onClick={onClose}>Close</Button>
 </div>
 </div>
 </CardHeader>
 <CardContent className="space-y-6">
 <div className="grid grid-cols-2 md:grid-cols-4 gap-4 text-sm">
 <div><p className="text-xs text-text-secondary">Owner</p><p>{userLabel(plan.ownerUserId, tenant)}</p></div>
 <div><p className="text-xs text-text-secondary">Created by</p><p>{userLabel(plan.createdByUserId, tenant)} · {formatInstant(plan.createdAt)}</p></div>
 <div><p className="text-xs text-text-secondary">Due</p><p>{formatDate(plan.dueDate)}{plan.overdue ? ' (overdue)' : ''}</p></div>
 <div><p className="text-xs text-text-secondary">Evidence linked</p><p>{plan.evidenceCount}</p></div>
 </div>
 {plan.description && <p className="text-sm text-text-secondary">{plan.description}</p>}
 {plan.status === 'SUBMITTED_FOR_REVIEW' && (
 <p className="text-sm rounded-md border border-border bg-surface-hover/50 px-3 py-2">
 <ShieldCheck size={14} className="inline mr-1.5" />
 Submission #{plan.submissionVersion} by {userLabel(plan.submittedByUserId, tenant)} at{' '}
 {formatInstant(plan.submittedAt)}. Evidence linked: {plan.evidenceCount}
 {plan.evidenceCount === 0 ? ' — no evidence is linked; the reviewer decides with that visible.' : '.'}
 {' '}Any material change withdraws this submission and requires resubmission.
 </p>
 )}
 {plan.status === 'RISK_ACCEPTED' && (
 <p className="text-sm rounded-md border border-border bg-surface-hover/50 px-3 py-2">
 <AlertTriangle size={14} className="inline mr-1.5" />
 Risk was accepted by a reviewer: the residual risk remains and the finding severity
 ({plan.severity}) is unchanged.
 </p>
 )}

 {canEdit && (
 <section>
 <h3 className="text-sm font-semibold mb-3">Plan details</h3>
 <div className="grid md:grid-cols-2 gap-4">
 <div><label className={labelCls} htmlFor="plan-title">Title</label>
 <Input id="plan-title" value={title} onChange={e => setTitle(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="plan-status">Progress status</label>
 <select id="plan-status" className={`${selectCls} w-full`} value={status} onChange={e => setStatus(e.target.value)}>
 <option value="OPEN">Open</option>
 <option value="IN_PROGRESS">In progress</option>
 <option value="REOPENED">Reopened</option>
 </select></div>
 <div className="md:col-span-2"><label className={labelCls} htmlFor="plan-desc">Description</label>
 <Textarea id="plan-desc" value={description} onChange={e => setDescription(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="plan-owner">Owner user ID{manager ? '' : ' (managers reassign)'}</label>
 <Input id="plan-owner" value={ownerUserId} disabled={!manager} onChange={e => setOwnerUserId(e.target.value)} /></div>
 <div><label className={labelCls} htmlFor="plan-due">Due date</label>
 <Input id="plan-due" type="date" value={dueDate} onChange={e => setDueDate(e.target.value)} /></div>
 <div className="md:col-span-2"><label className={labelCls} htmlFor="plan-reason">Reason (required for owner / due-date changes)</label>
 <Input id="plan-reason" value={reason} onChange={e => setReason(e.target.value)} /></div>
 </div>
 <Button className="mt-3" size="sm" disabled={busy} onClick={savePlan}>Save plan</Button>
 </section>
 )}

 <section>
 <h3 className="text-sm font-semibold mb-1">Actions</h3>
 <p className="text-xs text-text-secondary mb-3">
 Completing every action does not close the plan — closure is a separate reviewer decision.
 </p>
 {detail.actions.length === 0 && <p className="text-sm text-text-secondary">No actions yet. A plan needs at least one action before submission.</p>}
 <div className="space-y-2">
 {detail.actions.map(action => (
 <ActionRow key={`${action.id}-${action.version}`} action={action} plan={plan} tenant={tenant}
 busy={busy} run={run} />
 ))}
 </div>
 {canEdit && (
 <div className="grid md:grid-cols-4 gap-3 mt-4">
 <div className="md:col-span-2"><label className={labelCls} htmlFor="action-title">New action</label>
 <Input id="action-title" value={actionTitle} onChange={e => setActionTitle(e.target.value)} placeholder="What must be done?" /></div>
 <div><label className={labelCls} htmlFor="action-owner">Owner user ID (optional)</label>
 <Input id="action-owner" value={actionOwner} onChange={e => setActionOwner(e.target.value)} placeholder="UUID" /></div>
 <div><label className={labelCls} htmlFor="action-due">Due date</label>
 <Input id="action-due" type="date" value={actionDue} onChange={e => setActionDue(e.target.value)} /></div>
 <div><Button size="sm" disabled={busy || !actionTitle.trim()} onClick={() => {
 if (actionOwner.trim() && !UUID_PATTERN.test(actionOwner.trim())) {
 showToast('Action owner must be a user ID (UUID).', 'error');
 return;
 }
 void run(
 () => createAction(plan.id, {
 title: actionTitle.trim(),
 description: null,
 ownerUserId: actionOwner.trim() || null,
 dueDate: actionDue || null,
 }),
 'Action added.',
 );
 }}><Plus size={14} className="mr-1" /> Add action</Button></div>
 </div>
 )}
 </section>

 <DocumentEvidenceSection targetType="REMEDIATION_PLAN" targetId={plan.id} />

 <section>
 <h3 className="text-sm font-semibold mb-3">Review &amp; decision</h3>
 {canSubmit && (
 <div className="flex flex-wrap items-center gap-3 mb-3">
 <Button size="sm" disabled={busy || detail.actions.length === 0}
 onClick={() => void run(() => submitPlan(plan.id, plan.version), 'Submitted for independent review.')}>
 <CheckCircle2 size={14} className="mr-1.5" /> Submit for review
 </Button>
 {detail.actions.length === 0 && <span className="text-xs text-text-secondary">Add at least one action first.</span>}
 </div>
 )}
 {plan.status === 'SUBMITTED_FOR_REVIEW' && !manager && (
 <p className="text-sm text-text-secondary">Awaiting an owner/admin reviewer. Members cannot decide submissions.</p>
 )}
 {plan.status === 'SUBMITTED_FOR_REVIEW' && manager && selfDecision && (
 <p className="text-sm text-text-secondary">
 You submitted, own this plan, or own one of its actions, so you cannot decide this
 submission — self-decision is blocked. Another owner/admin must review it.
 </p>
 )}
 {(canDecide || canReopen) && (
 <div className="space-y-3">
 <div><label className={labelCls} htmlFor="decision-reason">Decision reason (required, recorded)</label>
 <Textarea id="decision-reason" value={decisionReason} onChange={e => setDecisionReason(e.target.value)}
 placeholder={canReopen ? 'Why is this being reopened?' : 'Why is this the right decision? For risk acceptance, state the residual risk that remains.'} /></div>
 <div className="flex flex-wrap gap-2">
 {canDecide && <>
 <Button size="sm" disabled={busy} onClick={() => decide('CLOSE_COMPLETED')}>Close — completed</Button>
 <Button size="sm" variant="secondary" disabled={busy} onClick={() => decide('ACCEPT_RISK')}>Accept risk</Button>
 <Button size="sm" variant="danger" disabled={busy} onClick={() => decide('REJECT_SUBMISSION')}>Reject submission</Button>
 </>}
 {canReopen && (
 <Button size="sm" disabled={busy} onClick={() => decide('REOPEN')}>
 <Clock size={14} className="mr-1.5" /> Reopen plan
 </Button>
 )}
 </div>
 </div>
 )}
 {terminal && !manager && (
 <p className="text-sm text-text-secondary">This plan is {(PLAN_STATUS_LABELS[plan.status] ?? plan.status).toLowerCase()}. Only an owner/admin can reopen it.</p>
 )}
 </section>

 <section>
 <h3 className="text-sm font-semibold mb-3"><FileText size={14} className="inline mr-1.5" />Decision history</h3>
 {detail.decisions.length === 0 && <p className="text-sm text-text-secondary">No decisions recorded yet.</p>}
 <div className="space-y-2">
 {detail.decisions.map(decision => (
 <div key={decision.id} className="rounded-md border border-border px-3 py-2 text-sm">
 <p className="font-medium">{DECISION_LABELS[decision.decisionType] ?? decision.decisionType}
 <span className="text-text-secondary font-normal"> · submission #{decision.submissionVersion} · {formatInstant(decision.decidedAt)} · by {userLabel(decision.decidedByUserId, tenant)}</span></p>
 <p className="text-text-secondary mt-0.5">{decision.reason}</p>
 {decision.previousDecisionId && (
 <p className="text-xs text-text-secondary mt-0.5">Supersedes decision {decision.previousDecisionId.slice(0, 8)}… (preserved above)</p>
 )}
 </div>
 ))}
 </div>
 </section>
 </CardContent>
 </Card>
 );
}

function ActionRow({ action, plan, tenant, busy, run }: {
 action: ApiAction;
 plan: ApiPlan;
 tenant: TenantContext;
 busy: boolean;
 run: (work: () => Promise<unknown>, success: string) => Promise<void>;
}) {
 const manager = isManager(tenant);
 const me = tenant.userId;
 const terminal = plan.status === 'CLOSED' || plan.status === 'RISK_ACCEPTED';
 const canEdit = !terminal && (manager || action.ownerUserId === me
 || plan.ownerUserId === me || plan.createdByUserId === me);
 const [status, setStatus] = useState(action.status);
 const [ownerUserId, setOwnerUserId] = useState(action.ownerUserId ?? '');
 const [dueDate, setDueDate] = useState(action.dueDate ?? '');
 const [reason, setReason] = useState('');
 const [editing, setEditing] = useState(false);

 const save = () => {
 if (ownerUserId.trim() && !UUID_PATTERN.test(ownerUserId.trim())) {
 showToast('Action owner must be a user ID (UUID).', 'error');
 return;
 }
 void run(
 () => updateAction(plan.id, action.id, {
 expectedVersion: action.version,
 title: action.title,
 description: action.description,
 ownerUserId: ownerUserId.trim() || null,
 dueDate: dueDate || null,
 status,
 reason: reason.trim() || null,
 }),
 'Action updated.',
 );
 };

 return (
 <div className="rounded-md border border-border px-3 py-2 text-sm">
 <div className="flex flex-wrap items-center gap-3">
 <span className="font-medium flex-1 min-w-40">{action.title}</span>
 <span className="text-text-secondary">{userLabel(action.ownerUserId, tenant)}</span>
 <span className="text-text-secondary">{formatDate(action.dueDate)}{action.overdue ? ' · overdue' : ''}</span>
 <StatusBadge
 status={action.status === 'COMPLETED' ? 'success' : action.status === 'BLOCKED' ? 'critical' : 'info'}
 label={ACTION_STATUS_LABELS[action.status] ?? action.status} />
 {canEdit && (
 <>
 <select aria-label={`Status for ${action.title}`} className={selectCls} value={status}
 onChange={e => setStatus(e.target.value as ApiAction['status'])}>
 {Object.entries(ACTION_STATUS_LABELS).map(([value, label]) => (
 <option key={value} value={value}>{label}</option>
 ))}
 </select>
 <Button size="sm" variant="outline" disabled={busy} onClick={save}>Save</Button>
 <Button size="sm" variant="ghost" onClick={() => setEditing(!editing)}>
 {editing ? 'Hide' : 'Owner / due'}
 </Button>
 </>
 )}
 </div>
 {editing && canEdit && (
 <div className="grid md:grid-cols-3 gap-3 mt-3">
 <div><label className={labelCls}>Owner user ID{manager ? '' : ' (managers reassign)'}</label>
 <Input value={ownerUserId} disabled={!manager} onChange={e => setOwnerUserId(e.target.value)} placeholder="Unassigned" /></div>
 <div><label className={labelCls}>Due date</label>
 <Input type="date" value={dueDate} onChange={e => setDueDate(e.target.value)} /></div>
 <div><label className={labelCls}>Reason (owner / due changes)</label>
 <Input value={reason} onChange={e => setReason(e.target.value)} /></div>
 </div>
 )}
 </div>
 );
}
