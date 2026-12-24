// src/features/scenario-execution/ExecutionPanel.tsx
import { useCallback, useEffect, useState } from 'react';
import { Button } from '../../shared/ui/core';
import { DataTable, ReferenceId, StatusChip } from '../../shared/ui/ledger';
import { Checkbox, Input, Textarea } from '../../shared/ui/forms';
import { showToast } from '../../shared/ui/toast';
import type { TenantContext } from '../../shared/api/session';
import { isManager, userLabel, formatInstant } from '../remediation/service';
import { loadEligibleFindings, loadPlans as loadRemediationPlans } from '../remediation/service';
import type { ApiEligibleFinding, ApiPlan } from '../remediation/api';
import { loadRecords } from '../monitoring/service';
import type { ApiMonitoringRecord } from '../monitoring/api';
import type { ApiCapability, ApiExecutionDetail, ApiExecutionPlan, ApiInstruction } from './api';
import {
 ACTION_LABELS,
 EXECUTION_NOTICE,
 HISTORY_EVENT_LABELS,
 INSTRUCTION_STATUS_LABELS,
 PLAN_STATUS_LABELS,
 addInstruction,
 apiErrorMessage,
 authorizeInstruction,
 cancelExecutionPlan,
 cancelInstruction,
 createExecutionPlan,
 executeInstruction,
 loadCapabilities,
 loadPlanDetail,
 loadPlansForPackage,
 retryInstruction,
} from './service';

/**
 * Decision execution and follow-through (M3.19), shown inside the package
 * detail. Package approval confirms independent review of the proposal;
 * operational execution requires separate authorization. Each instruction is
 * proposed, separately authorized by a manager who did not author it (with an
 * explicit confirmation), and only then executed. Every state rendered here
 * is server-confirmed — no optimistic success, no mock data, and unsupported
 * actions are shown as not executable, never simulated.
 */

const selectCls = 'flex h-8 w-full rounded-md border border-border-strong bg-surface px-3 py-1 text-body transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info disabled:opacity-50';
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const CADENCES = ['WEEKLY', 'MONTHLY', 'QUARTERLY', 'SEMIANNUALLY', 'ANNUALLY'];
const REVIEW_OUTCOMES = ['NO_CHANGE', 'ISSUE_IDENTIFIED', 'FOLLOW_UP_REQUIRED'];

function planChip(plan: ApiExecutionPlan) {
 switch (plan.status) {
 case 'COMPLETED': return <StatusChip tone="low" label={PLAN_STATUS_LABELS[plan.status]} />;
 case 'BLOCKED':
 case 'PARTIALLY_EXECUTED': return <StatusChip tone="moderate" label={PLAN_STATUS_LABELS[plan.status]} />;
 case 'READY': return <StatusChip tone="info" label={PLAN_STATUS_LABELS[plan.status]} />;
 default: return <StatusChip tone="neutral" label={PLAN_STATUS_LABELS[plan.status]} />;
 }
}

function instructionChip(instruction: ApiInstruction) {
 switch (instruction.status) {
 case 'SUCCEEDED': return <StatusChip tone="low" label={INSTRUCTION_STATUS_LABELS[instruction.status]} />;
 case 'FAILED': return <StatusChip tone="critical" label={INSTRUCTION_STATUS_LABELS[instruction.status]} />;
 case 'BLOCKED': return <StatusChip tone="moderate" label={INSTRUCTION_STATUS_LABELS[instruction.status]} />;
 case 'AUTHORIZED':
 case 'EXECUTING': return <StatusChip tone="info" label={INSTRUCTION_STATUS_LABELS[instruction.status]} />;
 default: return <StatusChip tone="neutral" label={INSTRUCTION_STATUS_LABELS[instruction.status]} />;
 }
}

function parameterSummary(instruction: ApiInstruction, tenant: TenantContext | null): string {
 const params = instruction.parameters;
 const parts: string[] = [];
 const text = (field: string) => (typeof params[field] === 'string' ? (params[field] as string) : null);
 if (text('title')) parts.push(`title “${text('title')}”`);
 if (text('ownerUserId')) parts.push(`owner ${userLabel(text('ownerUserId'), tenant)}`);
 if (text('newOwnerUserId')) {
 parts.push(`owner ${userLabel(text('expectedCurrentOwnerUserId'), tenant)} → ${userLabel(text('newOwnerUserId'), tenant)}`);
 }
 if (text('newCadence')) parts.push(`cadence ${text('expectedCurrentCadence') ?? '?'} → ${text('newCadence')}`);
 if (text('outcome')) parts.push(`review outcome ${text('outcome')}`);
 if (text('dueDate')) parts.push(`due ${text('dueDate')}`);
 if (text('reason')) parts.push(`reason “${text('reason')}”`);
 return parts.join(' · ') || 'No parameters recorded.';
}

function expectedEffect(instruction: ApiInstruction): string {
 switch (instruction.actionType) {
 case 'REMEDIATION_PLAN_CREATE':
 return 'Creates one remediation plan for the approved finding (blocked if an active plan already exists).';
 case 'REMEDIATION_ACTION_CREATE':
 return 'Creates one remediation action, born not started; no status is changed silently.';
 case 'REMEDIATION_OWNER_ASSIGN':
 return 'Reassigns the remediation plan owner. Reassigning a submitted plan withdraws its submission.';
 case 'MONITORING_OWNER_ASSIGN':
 return 'Reassigns the monitoring record owner; cadence and history are preserved.';
 case 'MONITORING_CADENCE_CHANGE':
 return 'Changes the monitoring cadence and re-derives the next review date.';
 case 'MONITORING_FOLLOW_UP_REVIEW':
 return 'Records one monitoring review; an issue outcome also raises the existing risk event.';
 default:
 return 'Unsupported action — not executable.';
 }
}

interface BuilderState {
 actionType: string;
 targetId: string;
 title: string;
 description: string;
 ownerUserId: string;
 dueDate: string;
 newOwnerUserId: string;
 reason: string;
 newCadence: string;
 outcome: string;
 notes: string;
 idempotencyKey: string;
}

function emptyBuilder(): BuilderState {
 return {
 actionType: 'REMEDIATION_PLAN_CREATE',
 targetId: '',
 title: '',
 description: '',
 ownerUserId: '',
 dueDate: '',
 newOwnerUserId: '',
 reason: '',
 newCadence: 'MONTHLY',
 outcome: 'NO_CHANGE',
 notes: '',
 idempotencyKey: `ui-${crypto.randomUUID()}`,
 };
}

export function ExecutionPanel({
 packageId,
 packageStatus,
 tenant,
}: {
 packageId: string;
 packageStatus: string;
 tenant: TenantContext | null;
}) {
 const [capabilities, setCapabilities] = useState<ApiCapability[]>([]);
 const [plans, setPlans] = useState<ApiExecutionPlan[] | null>(null);
 const [detail, setDetail] = useState<ApiExecutionDetail | null>(null);
 const [error, setError] = useState<string | null>(null);
 const [busy, setBusy] = useState(false);
 const [builder, setBuilder] = useState<BuilderState>(emptyBuilder);
 const [findings, setFindings] = useState<ApiEligibleFinding[]>([]);
 const [remediationPlans, setRemediationPlans] = useState<ApiPlan[]>([]);
 const [records, setRecords] = useState<ApiMonitoringRecord[]>([]);
 const [confirmAuthorize, setConfirmAuthorize] = useState<Record<string, boolean>>({});
 const [cancelReasons, setCancelReasons] = useState<Record<string, string>>({});
 const [planCancelReason, setPlanCancelReason] = useState('');

 const approved = packageStatus === 'APPROVED';
 const manager = isManager(tenant);
 const me = tenant?.userId ?? null;

 const loadPlans = useCallback(async () => {
 if (!approved) return;
 try {
 const result = await loadPlansForPackage(packageId);
 setPlans(result.page.items);
 setError(null);
 } catch (loadError) {
 setError(apiErrorMessage(loadError));
 setPlans([]);
 }
 }, [approved, packageId]);

 useEffect(() => {
 let cancelled = false;
 loadCapabilities()
 .then(items => { if (!cancelled) setCapabilities(items); })
 .catch(() => { if (!cancelled) setCapabilities([]); });
 return () => { cancelled = true; };
 }, []);

 useEffect(() => {
 if (!approved) return;
 let cancelled = false;
 loadPlansForPackage(packageId)
 .then(result => {
 if (cancelled) return;
 setPlans(result.page.items);
 setError(null);
 })
 .catch((loadError: unknown) => {
 if (cancelled) return;
 setError(apiErrorMessage(loadError));
 setPlans([]);
 });
 return () => { cancelled = true; };
 }, [approved, packageId]);

 useEffect(() => {
 if (!approved) return;
 let cancelled = false;
 Promise.allSettled([loadEligibleFindings(), loadRemediationPlans({}), loadRecords({})])
 .then(([findingsResult, plansResult, recordsResult]) => {
 if (cancelled) return;
 if (findingsResult.status === 'fulfilled') setFindings(findingsResult.value);
 if (plansResult.status === 'fulfilled') setRemediationPlans(plansResult.value.plans);
 if (recordsResult.status === 'fulfilled') setRecords(recordsResult.value.records);
 })
 .catch(() => undefined);
 return () => { cancelled = true; };
 }, [approved]);

 const openPlan = async (planId: string) => {
 setBusy(true);
 try {
 setDetail(await loadPlanDetail(planId));
 setError(null);
 } catch (loadError) {
 setError(apiErrorMessage(loadError));
 } finally {
 setBusy(false);
 }
 };

 const run = async (
 action: () => Promise<ApiExecutionDetail>,
 message: (next: ApiExecutionDetail) => string,
 ) => {
 setBusy(true);
 try {
 const next = await action();
 setDetail(next);
 showToast(message(next), 'success');
 void loadPlans();
 } catch (actionError) {
 showToast(apiErrorMessage(actionError), 'error');
 } finally {
 setBusy(false);
 }
 };

 const outcomeMessage = (instructionId: string) => (next: ApiExecutionDetail) => {
 const instruction = next.instructions.find(item => item.id === instructionId);
 if (!instruction) return 'Server confirmed the update.';
 if (instruction.status === 'SUCCEEDED') return 'Execution succeeded (server-confirmed).';
 if (instruction.status === 'BLOCKED') {
 return `Execution blocked: ${instruction.failureDescription ?? instruction.failureCode ?? 'precondition not met'}`;
 }
 if (instruction.status === 'FAILED') {
 return `Execution failed: ${instruction.failureDescription ?? instruction.failureCode ?? 'domain operation refused'}`;
 }
 return `Instruction is now ${INSTRUCTION_STATUS_LABELS[instruction.status]}.`;
 };

 const targetOptions = (): { id: string; label: string }[] => {
 switch (builder.actionType) {
 case 'REMEDIATION_PLAN_CREATE':
 return findings.map(finding => ({
 id: finding.findingId,
 label: `${finding.title} (${finding.severity}${finding.hasActivePlan ? ', active plan exists' : ''})`,
 }));
 case 'REMEDIATION_ACTION_CREATE':
 case 'REMEDIATION_OWNER_ASSIGN':
 return remediationPlans.map(plan => ({
 id: plan.id,
 label: `${plan.title} — ${plan.findingTitle} (${plan.status})`,
 }));
 default:
 return records.map(record => ({
 id: record.id,
 label: `${record.targetLabel ?? record.targetType} (${record.status}, ${record.cadence})`,
 }));
 }
 };

 const submitInstruction = () => {
 if (!detail) return;
 if (!builder.targetId) {
 showToast('Select a target record first.', 'error');
 return;
 }
 const parameters: Record<string, unknown> = {};
 if (builder.actionType === 'REMEDIATION_PLAN_CREATE' || builder.actionType === 'REMEDIATION_ACTION_CREATE') {
 if (!builder.title.trim()) { showToast('A title is required.', 'error'); return; }
 parameters.title = builder.title.trim();
 if (builder.description.trim()) parameters.description = builder.description.trim();
 if (builder.ownerUserId.trim()) {
 if (!UUID_PATTERN.test(builder.ownerUserId.trim())) {
 showToast('Owner must be a user ID (UUID) of an active tenant member.', 'error');
 return;
 }
 parameters.ownerUserId = builder.ownerUserId.trim();
 } else if (builder.actionType === 'REMEDIATION_PLAN_CREATE') {
 showToast('An owner user ID is required to create a remediation plan.', 'error');
 return;
 }
 if (builder.dueDate) parameters.dueDate = builder.dueDate;
 }
 if (builder.actionType === 'REMEDIATION_OWNER_ASSIGN' || builder.actionType === 'MONITORING_OWNER_ASSIGN') {
 if (!UUID_PATTERN.test(builder.newOwnerUserId.trim())) {
 showToast('New owner must be a user ID (UUID) of an active tenant member.', 'error');
 return;
 }
 if (!builder.reason.trim()) { showToast('A reason is required.', 'error'); return; }
 parameters.newOwnerUserId = builder.newOwnerUserId.trim();
 parameters.reason = builder.reason.trim();
 }
 if (builder.actionType === 'MONITORING_CADENCE_CHANGE') {
 if (!builder.reason.trim()) { showToast('A reason is required.', 'error'); return; }
 parameters.newCadence = builder.newCadence;
 parameters.reason = builder.reason.trim();
 }
 if (builder.actionType === 'MONITORING_FOLLOW_UP_REVIEW') {
 parameters.outcome = builder.outcome;
 if (builder.notes.trim()) parameters.notes = builder.notes.trim();
 }
 const planId = detail.plan.id;
 void run(
 () => addInstruction(planId, {
 actionType: builder.actionType,
 targetId: builder.targetId,
 parameters,
 idempotencyKey: builder.idempotencyKey,
 }),
 () => {
 setBuilder(emptyBuilder());
 return 'Instruction proposed. It still needs separate authorization before execution.';
 },
 );
 };

 return (
 <div className="mt-8">
 <h3 className="text-sm font-semibold text-text-primary m-0">Decision execution and follow-through</h3>
 <div className="border border-status-warning bg-surface rounded-md p-4 mt-3" role="note">
 <p className="text-sm text-text-primary m-0">{EXECUTION_NOTICE}</p>
 <p className="text-xs text-text-secondary mt-2 mb-0">
 Nothing executes on approval or on authorization. Each instruction is proposed, separately
 authorized by a manager who did not author it, and only then executed through the existing
 remediation / monitoring workflows. Succeeded instructions cannot be undone here.
 </p>
 </div>

 {capabilities.length > 0 && (
 <div className="mt-4">
 <h4 className="text-sm font-semibold text-text-primary m-0">Execution capability matrix</h4>
 <div className="mt-2">
 <DataTable
 caption="Execution capability matrix"
 columns={[
 { key: 'capability', header: 'Capability', render: (capability) => <span className="font-medium text-text-primary">{capability.label}</span> },
 {
 key: 'support',
 header: 'Support',
 render: (capability) => (capability.supported
 ? <StatusChip tone="low" label="Supported" />
 : <StatusChip tone="neutral" label="Not executable here" />),
 },
 {
 key: 'detail',
 header: 'Operation and authorization',
 render: (capability) => (capability.supported
 ? `supported via ${capability.existingOperation}. ${capability.authorization}.`
 : `not executable here. ${capability.note}`),
 },
 ]}
 rows={capabilities}
 rowKey={(capability) => capability.actionType}
 />
 </div>
 </div>
 )}

 {!approved && (
 <p className="text-sm text-text-secondary mt-4" role="note">
 Execution plans can only be created from an approved package. This package is not approved,
 so nothing here can execute.
 </p>
 )}

 {approved && (
 <>
 {error && <p className="text-sm text-risk-critical mt-4" role="alert">{error}</p>}
 <div className="flex flex-wrap items-center gap-3 mt-4">
 <Button
 type="button" variant="primary" size="sm" disabled={busy}
 onClick={() => void run(
 () => createExecutionPlan(packageId),
 () => 'Draft execution plan created. Propose instructions, then seek separate authorization.',
 )}
 >
 Create execution plan
 </Button>
 {plans !== null && plans.length === 0 && !error && (
 <span className="text-sm text-text-secondary">No execution plans for this package yet.</span>
 )}
 </div>
 {plans !== null && plans.length > 0 && (
 <div className="mt-3">
 <DataTable
 caption="Execution plans for this package"
 columns={[
 {
 key: 'plan',
 header: 'Plan',
 render: (plan) => (
 <button
 type="button"
 className="font-medium text-text-primary underline-offset-2 hover:underline text-left"
 onClick={() => void openPlan(plan.id)}
 >
 Plan from {formatInstant(plan.createdAt)} by {userLabel(plan.createdByUserId, tenant)}
 </button>
 ),
 },
 { key: 'status', header: 'Status', render: (plan) => planChip(plan) },
 {
 key: 'submission',
 header: 'Approved submission',
 numeric: true,
 render: (plan) => <span className="font-mono">#{plan.approvedSubmissionVersion}</span>,
 },
 {
 key: 'instructions',
 header: 'Instructions succeeded',
 numeric: true,
 render: (plan) => <span className="font-mono">{plan.instructionSucceeded}/{plan.instructionTotal}</span>,
 },
 ]}
 rows={plans}
 rowKey={(plan) => plan.id}
 />
 </div>
 )}
 </>
 )}

 {detail && (
 <div className="mt-6">
 <div className="flex flex-wrap items-center gap-3">
 <h4 className="text-sm font-semibold text-text-primary m-0">Execution plan</h4>
 {planChip(detail.plan)}
 <span className="text-xs text-text-secondary">
 approved submission #{detail.plan.approvedSubmissionVersion} · approval decision{' '}
 <ReferenceId value={detail.plan.approvalDecisionId} /> · created by {userLabel(detail.plan.createdByUserId, tenant)}
 </span>
 </div>
 {detail.plan.status === 'CANCELLED' && detail.plan.cancelReason && (
 <p className="text-sm text-text-secondary mt-1">
 Cancelled by {userLabel(detail.plan.cancelledByUserId, tenant)}: {detail.plan.cancelReason}
 </p>
 )}

 {detail.instructions.length === 0 && (
 <p className="text-sm text-text-secondary mt-3 mb-0">
 No instructions proposed yet. Approval alone executes nothing.
 </p>
 )}
 {detail.instructions.map(instruction => {
 const canAuthorize = instruction.status === 'PROPOSED' && manager
 && me !== null && instruction.createdByUserId !== me;
 const canExecute = ['AUTHORIZED', 'FAILED', 'BLOCKED'].includes(instruction.status);
 const canCancel = ['PROPOSED', 'AUTHORIZED', 'FAILED', 'BLOCKED'].includes(instruction.status);
 return (
 <section key={instruction.id} aria-label={ACTION_LABELS[instruction.actionType] ?? instruction.actionType} className="border border-border bg-surface rounded-md p-4 mt-3">
 <div className="flex flex-wrap items-center gap-2">
 <span className="font-medium text-text-primary">
 {ACTION_LABELS[instruction.actionType] ?? instruction.actionType}
 </span>
 {instructionChip(instruction)}
 <span className="text-xs text-text-secondary">
 target {instruction.targetType} <ReferenceId value={instruction.targetId} />
 </span>
 </div>
 <p className="text-sm text-text-secondary mt-2 mb-0">
 {parameterSummary(instruction, tenant)}
 </p>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Expected effect: {expectedEffect(instruction)}
 </p>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Proposed by {userLabel(instruction.createdByUserId, tenant)} at{' '}
 {formatInstant(instruction.createdAt)}
 {instruction.authorizedByUserId && (
 <> · authorized by {userLabel(instruction.authorizedByUserId, tenant)} at{' '}
 {formatInstant(instruction.authorizedAt)} (authorization is not execution)</>
 )}
 {instruction.executedByUserId && (
 <> · last executed by {userLabel(instruction.executedByUserId, tenant)} at{' '}
 {formatInstant(instruction.executedAt)} · attempts {instruction.attemptCount}</>
 )}
 </p>
 {instruction.precondition && !instruction.precondition.satisfied && (
 <p className="text-sm text-risk-critical mt-2 mb-0" role="alert">
 Precondition not met ({instruction.precondition.code}): {instruction.precondition.message}
 </p>
 )}
 {(instruction.status === 'FAILED' || instruction.status === 'BLOCKED') && (
 <p className="text-sm text-risk-critical mt-2 mb-0" role="alert">
 {instruction.failureCode}: {instruction.failureDescription}
 </p>
 )}
 {instruction.status === 'SUCCEEDED' && (
 <p className="text-sm text-text-secondary mt-2 mb-0">
 Result: {instruction.resultType}{' '}
 {instruction.resultId
 ? <ReferenceId value={instruction.resultId} />
 : instruction.resultId}. This cannot be undone here.
 </p>
 )}
 {instruction.status === 'CANCELLED' && instruction.cancelReason && (
 <p className="text-sm text-text-secondary mt-2 mb-0">
 Cancelled by {userLabel(instruction.cancelledByUserId, tenant)}: {instruction.cancelReason}
 </p>
 )}

 {instruction.status === 'PROPOSED' && (
 <div className="mt-3">
 {!manager && (
 <p className="text-xs text-text-secondary m-0" role="note">
 Authorization requires an owner or admin role, separate from package approval.
 </p>
 )}
 {manager && instruction.createdByUserId === me && (
 <p className="text-xs text-text-secondary m-0" role="note">
 Self-authorization is not allowed: another manager must authorize your instruction.
 </p>
 )}
 {canAuthorize && (
 <>
 <label className="flex items-start gap-2 text-sm text-text-secondary mt-2">
 <Checkbox
 checked={confirmAuthorize[instruction.id] ?? false}
 onChange={e => setConfirmAuthorize({
 ...confirmAuthorize,
 [instruction.id]: e.target.checked,
 })}
 />
 <span>
 I authorize this exact instruction ({ACTION_LABELS[instruction.actionType] ?? instruction.actionType}
 {' '}on {instruction.targetId}; {parameterSummary(instruction, tenant)}), under approval
 decision {detail.plan.approvalDecisionId} for submission
 #{detail.plan.approvedSubmissionVersion}. Authorization does not execute it; execution
 is a separate act and revalidates the target and the executor's permissions.
 </span>
 </label>
 <Button
 type="button" variant="primary" size="sm" className="mt-3"
 disabled={busy || !(confirmAuthorize[instruction.id] ?? false)}
 onClick={() => void run(
 () => authorizeInstruction(detail.plan.id, instruction.id),
 () => 'Instruction authorized. Nothing has executed yet.',
 )}
 >
 Authorize instruction
 </Button>
 </>
 )}
 </div>
 )}

 <div className="flex flex-wrap items-end gap-3 mt-3">
 {canExecute && (
 <Button
 type="button" variant="primary" size="sm" disabled={busy}
 onClick={() => void run(
 () => (instruction.status === 'AUTHORIZED'
 ? executeInstruction(detail.plan.id, instruction.id)
 : retryInstruction(detail.plan.id, instruction.id)),
 outcomeMessage(instruction.id),
 )}
 >
 {instruction.status === 'AUTHORIZED' ? 'Execute now' : 'Retry execution'}
 </Button>
 )}
 {canCancel && (
 <>
 <label className="text-xs text-text-secondary">Cancel reason (required)
 <Input
 className="mt-1"
 value={cancelReasons[instruction.id] ?? ''}
 onChange={e => setCancelReasons({ ...cancelReasons, [instruction.id]: e.target.value })}
 /></label>
 <Button
 type="button" variant="outline" size="sm"
 disabled={busy || !(cancelReasons[instruction.id] ?? '').trim()}
 onClick={() => void run(
 () => cancelInstruction(
 detail.plan.id,
 instruction.id,
 (cancelReasons[instruction.id] ?? '').trim(),
 ),
 () => 'Instruction cancelled. History is preserved.',
 )}
 >
 Cancel instruction
 </Button>
 </>
 )}
 </div>
 </section>
 );
 })}

 {detail.plan.status !== 'CANCELLED' && (
 <div className="mt-6">
 <h4 className="text-sm font-semibold text-text-primary m-0">Propose an instruction</h4>
 <p className="text-xs text-text-secondary mt-1">
 Only supported actions can be proposed. Risk acceptance routes to the remediation decision
 workflow; grant revocation and vendor status changes are not executable here.
 </p>
 <div className="grid gap-4 mt-3">
 <label className="text-xs text-text-secondary">Action
 <select
 aria-label="Execution action" className={`${selectCls} mt-1`} value={builder.actionType}
 onChange={e => setBuilder({ ...builder, actionType: e.target.value, targetId: '' })}
 >
 {capabilities.filter(capability => capability.supported).map(capability => (
 <option key={capability.actionType} value={capability.actionType}>{capability.label}</option>
 ))}
 </select></label>
 <label className="text-xs text-text-secondary">Target record
 <select
 aria-label="Execution target" className={`${selectCls} mt-1`} value={builder.targetId}
 onChange={e => setBuilder({ ...builder, targetId: e.target.value })}
 >
 <option value="">Select a target…</option>
 {targetOptions().map(option => (
 <option key={option.id} value={option.id}>{option.label}</option>
 ))}
 </select></label>
 {(builder.actionType === 'REMEDIATION_PLAN_CREATE' || builder.actionType === 'REMEDIATION_ACTION_CREATE') && (
 <>
 <label className="text-xs text-text-secondary">Title (required)
 <Input className="mt-1" value={builder.title} onChange={e => setBuilder({ ...builder, title: e.target.value })} /></label>
 <label className="text-xs text-text-secondary">Description
 <Textarea className="mt-1" value={builder.description} onChange={e => setBuilder({ ...builder, description: e.target.value })} /></label>
 <div className="grid gap-4 md:grid-cols-2">
 <label className="text-xs text-text-secondary">
 Owner user ID (UUID{builder.actionType === 'REMEDIATION_PLAN_CREATE' ? ', required' : ', optional'})
 <Input className="mt-1" value={builder.ownerUserId} onChange={e => setBuilder({ ...builder, ownerUserId: e.target.value })} /></label>
 <label className="text-xs text-text-secondary">Due date
 <Input className="mt-1" type="date" value={builder.dueDate} onChange={e => setBuilder({ ...builder, dueDate: e.target.value })} /></label>
 </div>
 </>
 )}
 {(builder.actionType === 'REMEDIATION_OWNER_ASSIGN' || builder.actionType === 'MONITORING_OWNER_ASSIGN') && (
 <>
 <label className="text-xs text-text-secondary">New owner user ID (UUID, required)
 <Input className="mt-1" value={builder.newOwnerUserId} onChange={e => setBuilder({ ...builder, newOwnerUserId: e.target.value })} /></label>
 <label className="text-xs text-text-secondary">Reason (required)
 <Input className="mt-1" value={builder.reason} onChange={e => setBuilder({ ...builder, reason: e.target.value })} /></label>
 </>
 )}
 {builder.actionType === 'MONITORING_CADENCE_CHANGE' && (
 <>
 <label className="text-xs text-text-secondary">New cadence
 <select
 aria-label="New cadence" className={`${selectCls} mt-1`} value={builder.newCadence}
 onChange={e => setBuilder({ ...builder, newCadence: e.target.value })}
 >
 {CADENCES.map(cadence => <option key={cadence} value={cadence}>{cadence}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Reason (required)
 <Input className="mt-1" value={builder.reason} onChange={e => setBuilder({ ...builder, reason: e.target.value })} /></label>
 </>
 )}
 {builder.actionType === 'MONITORING_FOLLOW_UP_REVIEW' && (
 <>
 <label className="text-xs text-text-secondary">Review outcome
 <select
 aria-label="Review outcome" className={`${selectCls} mt-1`} value={builder.outcome}
 onChange={e => setBuilder({ ...builder, outcome: e.target.value })}
 >
 {REVIEW_OUTCOMES.map(outcome => <option key={outcome} value={outcome}>{outcome}</option>)}
 </select></label>
 <label className="text-xs text-text-secondary">Notes
 <Textarea className="mt-1" value={builder.notes} onChange={e => setBuilder({ ...builder, notes: e.target.value })} /></label>
 </>
 )}
 </div>
 <Button type="button" variant="primary" size="sm" className="mt-4" disabled={busy} onClick={submitInstruction}>
 Propose instruction
 </Button>
 </div>
 )}

 {!['COMPLETED', 'CANCELLED'].includes(detail.plan.status) && (
 <div className="mt-6">
 <h4 className="text-sm font-semibold text-text-primary m-0">Cancel execution plan</h4>
 <p className="text-xs text-text-secondary mt-1">
 Cancels pending instructions only; succeeded instructions and their history stand.
 </p>
 <label className="text-xs text-text-secondary block mt-2">Reason (required)
 <Input className="mt-1" value={planCancelReason} onChange={e => setPlanCancelReason(e.target.value)} /></label>
 <Button
 type="button" variant="outline" size="sm" className="mt-3"
 disabled={busy || !planCancelReason.trim()}
 onClick={() => void run(
 () => cancelExecutionPlan(detail.plan.id, planCancelReason.trim()),
 () => 'Execution plan cancelled. Succeeded history stands.',
 )}
 >
 Cancel plan
 </Button>
 </div>
 )}

 <div className="mt-6">
 <h4 className="text-sm font-semibold text-text-primary m-0">Execution history</h4>
 <p className="text-xs text-text-secondary mt-1">
 Authorization and execution are distinct recorded acts, each with its own actor.
 </p>
 {detail.history.length === 0 && (
 <p className="text-sm text-text-secondary mt-2 mb-0">No history yet.</p>
 )}
 {detail.history.length > 0 && (
 <div className="mt-2">
 <DataTable
 caption="Execution history"
 columns={[
 {
 key: 'event',
 header: 'Event',
 render: (event) => (
 <span className="font-medium text-text-primary">
 {HISTORY_EVENT_LABELS[event.eventType] ?? event.eventType}
 </span>
 ),
 },
 { key: 'actor', header: 'Actor', render: (event) => userLabel(event.actorUserId, tenant) },
 { key: 'when', header: 'When', render: (event) => <span className="font-mono text-xs">{formatInstant(event.createdAt)}</span> },
 {
 key: 'detail',
 header: 'Detail',
 render: (event) => (
 <span>
 {typeof event.details.failureCode === 'string' && (
 <>{event.details.failureCode}: {String(event.details.failureDescription ?? '')}</>
 )}
 {typeof event.details.reason === 'string' && <>reason: {event.details.reason}</>}
 </span>
 ),
 },
 ]}
 rows={detail.history}
 rowKey={(event) => event.id}
 />
 </div>
 )}
 </div>
 </div>
 )}
 </div>
 );
}