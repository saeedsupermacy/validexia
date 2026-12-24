// src/features/outcome-assessments/OutcomeAssessmentsPanel.tsx
import { useCallback, useEffect, useState } from 'react';
import { Button } from '../../shared/ui/core';
import {
 DataTable, DecisionStamp, MetadataList, ReferenceId, StatusChip,
} from '../../shared/ui/ledger';
import type { TenantContext } from '../../shared/api/session';
import { documentsApi, type ApiDocument } from '../documents/api';
import { ensureTenantContext } from '../../shared/api/session';
import { formatInstant, isManager, userLabel } from '../remediation/service';
import type {
 ApiAssessment,
 ApiAssessmentContent,
 ApiAssessmentDetail,
 ApiFollowUpEligibility,
 ApiFollowUpSourceRef,
 ApiLineagePage,
 ApiScopeRef,
 Conclusion,
 DecisionType,
 FollowUpTrigger,
 ObservedClassification,
 ScopeType,
} from './api';
import {
 ASSESSMENT_NOTICE,
 CONCLUSION_LABELS,
 DECISION_LABELS,
 FOLLOW_UP_NOTICE,
 FOLLOW_UP_TRIGGER_LABELS,
 LIMITATION_LABELS,
 OBSERVED_LABELS,
 SCOPE_LABELS,
 SOURCE_TYPE_LABELS,
 STATUS_LABELS,
 apiErrorMessage,
 createAssessment,
 createFollowUp,
 decideAssessment,
 loadAssessments,
 loadDetail,
 loadFollowUpEligibility,
 loadLineage,
 reviseAssessment,
 submitAssessment,
 updateDraft,
 withdrawAssessment,
} from './service';

/**
 * Outcome evidence capture and independent effectiveness review (M3.21).
 * In a package context this is the structured assessment form bound to the
 * exact approved version, execution plan, and explicit scope; in the
 * Decisions workspace it is the reviewer queue. Evidence is selected from
 * existing documents (no duplicate upload), submission freezes the exact
 * version after an explicit confirmation, and decisions are independent —
 * the submitter never sees decision controls and the backend is
 * authoritative. No mock data, no autonomous controls.
 */

export interface ScopeOptions {
 plans: { id: string; status: string; approvedSubmissionVersion: number }[];
 instructions: { id: string; planId: string; label: string; status: string }[];
 remediation: { planId: string; title: string; status: string }[];
 monitoring: { recordId: string; label: string; status: string }[];
}

const selectCls = 'flex h-8 w-full rounded-md border border-border-strong bg-surface px-3 py-1 text-body transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info disabled:opacity-50';
const inputCls = selectCls;
const textareaCls = 'w-full rounded-md border border-border-strong bg-surface px-3 py-2 text-body transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info disabled:opacity-50';
const labelCls = 'block text-xs text-text-secondary mt-3';

interface SourceForm {
 available: boolean;
 description: string;
 sourceType: string;
 sourceId: string;
 sourceLabel: string;
 observedDate: string;
}

interface EvidenceForm {
 documentId: string;
 source: string;
 why: string;
}

interface FormState {
 executionPlanId: string;
 scopeType: ScopeType;
 scopeIds: string[];
 observedClassification: string;
 observedExplanation: string;
 baseline: SourceForm;
 current: SourceForm;
 comparisonSupported: boolean;
 evidence: EvidenceForm[];
 limitations: string[];
 limitationNote: string;
 conclusion: string;
 conclusionExplanation: string;
 remainingGap: string;
 isFollowUp: boolean;
 comparisonNewInformation: string;
 comparisonChanged: string;
 comparisonUnchanged: string;
 comparisonUnknown: string;
 comparisonJustification: string;
}

const emptySource = (): SourceForm => ({
 available: false, description: '', sourceType: 'NONE', sourceId: '', sourceLabel: '', observedDate: '',
});

const emptyForm = (planId: string): FormState => ({
 executionPlanId: planId,
 scopeType: 'INSTRUCTION',
 scopeIds: [],
 observedClassification: '',
 observedExplanation: '',
 baseline: emptySource(),
 current: emptySource(),
 comparisonSupported: false,
 evidence: [],
 limitations: [],
 limitationNote: '',
 conclusion: '',
 conclusionExplanation: '',
 remainingGap: '',
 isFollowUp: false,
 comparisonNewInformation: '',
 comparisonChanged: '',
 comparisonUnchanged: '',
 comparisonUnknown: '',
 comparisonJustification: '',
});

function sourceToForm(source: ApiAssessmentContent['baseline']): SourceForm {
 if (!source) return emptySource();
 return {
 available: source.available,
 description: source.description ?? '',
 sourceType: source.sourceType ?? 'NONE',
 sourceId: source.sourceId ?? '',
 sourceLabel: source.sourceLabel ?? '',
 observedDate: source.observedDate ?? '',
 };
}

function formFromDetail(detail: ApiAssessmentDetail): FormState {
 const a = detail.assessment;
 const c = a.content;
 return {
 executionPlanId: a.executionPlanId,
 scopeType: a.scopeType,
 scopeIds: a.scopeRefs.map(ref => ref.id),
 observedClassification: c.observedClassification ?? '',
 observedExplanation: c.observedExplanation ?? '',
 baseline: sourceToForm(c.baseline),
 current: sourceToForm(c.current),
 comparisonSupported: c.comparisonSupported ?? false,
 evidence: (c.evidenceNotes ?? []).map(note => ({ ...note })),
 limitations: c.limitations ?? [],
 limitationNote: c.limitationNote ?? '',
 conclusion: c.conclusion ?? '',
 conclusionExplanation: c.conclusionExplanation ?? '',
 remainingGap: c.remainingGap ?? '',
 isFollowUp: a.parentAssessmentId !== null,
 comparisonNewInformation: c.comparison?.newInformation ?? '',
 comparisonChanged: c.comparison?.changed ?? '',
 comparisonUnchanged: c.comparison?.unchanged ?? '',
 comparisonUnknown: c.comparison?.unknown ?? '',
 comparisonJustification: c.comparison?.justification ?? '',
 };
}

function sourceFromForm(source: SourceForm) {
 return {
 available: source.available,
 description: source.description.trim() || null,
 sourceType: source.available ? source.sourceType : 'NONE',
 sourceId: source.available && source.sourceId.trim() ? source.sourceId.trim() : null,
 sourceLabel: source.sourceLabel.trim() || null,
 observedDate: source.available && source.observedDate ? source.observedDate : null,
 };
}

function contentFromForm(form: FormState): ApiAssessmentContent {
 return {
 observedClassification: (form.observedClassification || null) as ObservedClassification | null,
 observedExplanation: form.observedExplanation.trim() || null,
 baseline: sourceFromForm(form.baseline),
 current: sourceFromForm(form.current),
 comparisonSupported: form.comparisonSupported,
 evidenceNotes: form.evidence,
 limitations: form.limitations,
 limitationNote: form.limitationNote.trim() || null,
 conclusion: (form.conclusion || null) as Conclusion | null,
 conclusionExplanation: form.conclusionExplanation.trim() || null,
 remainingGap: form.remainingGap.trim() || null,
 comparison: form.isFollowUp ? {
 newInformation: form.comparisonNewInformation.trim() || null,
 changed: form.comparisonChanged.trim() || null,
 unchanged: form.comparisonUnchanged.trim() || null,
 unknown: form.comparisonUnknown.trim() || null,
 justification: form.comparisonJustification.trim() || null,
 } : null,
 };
}

function scopeRefsFromForm(form: FormState): ApiScopeRef[] {
 const type = form.scopeType === 'REMEDIATION_OUTCOME'
 ? 'REMEDIATION_PLAN' as const
 : form.scopeType === 'MONITORING_OUTCOME'
 ? 'MONITORING_RECORD' as const
 : 'INSTRUCTION' as const;
 return form.scopeIds.map(id => ({ type, id }));
}

function statusMark(assessment: ApiAssessment) {
 if (assessment.status === 'APPROVED') {
 return <DecisionStamp tone="approved" label={STATUS_LABELS[assessment.status] ?? assessment.status} />;
 }
 if (assessment.status === 'REJECTED') {
 return <DecisionStamp tone="rejected" label={STATUS_LABELS[assessment.status] ?? assessment.status} />;
 }
 const tone = assessment.status === 'SUBMITTED' || assessment.status === 'CHANGES_REQUESTED'
 ? 'moderate' as const : 'neutral' as const;
 return <StatusChip tone={tone} label={STATUS_LABELS[assessment.status] ?? assessment.status} />;
}

function lineageDepth(item: ApiAssessment, items: ApiAssessment[]): number {
 let level = 0;
 let cursor: ApiAssessment | undefined = item;
 const byId = new Map(items.map(entry => [entry.id, entry]));
 while (cursor?.parentAssessmentId && level < 20) {
 cursor = byId.get(cursor.parentAssessmentId);
 level += 1;
 }
 return level;
}

function lineageLabels(item: ApiAssessment, lineage: ApiLineagePage): string[] {
 return [
 lineage.latestApprovedAssessmentId === item.id ? 'latest approved' : null,
 lineage.previousApprovedAssessmentId === item.id ? 'previous approved' : null,
 lineage.latestSubmittedAssessmentId === item.id ? 'latest submitted' : null,
 lineage.pendingAssessmentIds.includes(item.id) ? 'pending review' : null,
 ].filter((label): label is string => label !== null);
}

function lineageLabelMark(label: string) {
 if (label === 'latest approved') return <DecisionStamp key={label} tone="approved" label={label} />;
 if (label === 'latest submitted') return <StatusChip key={label} tone="info" label={label} />;
 if (label === 'pending review') return <StatusChip key={label} tone="moderate" label={label} />;
 return <StatusChip key={label} tone="neutral" label={label} />;
}

function SourceFields({
 title, value, onChange, disabled,
}: {
 title: string;
 value: SourceForm;
 onChange: (next: SourceForm) => void;
 disabled: boolean;
}) {
 return (
 <fieldset className="border border-border rounded-md p-3 mt-3">
 <legend className="text-xs font-semibold text-text-primary px-1">{title}</legend>
 <label className="flex items-center gap-2 text-sm text-text-secondary">
 <input
 type="checkbox"
 checked={value.available}
 disabled={disabled}
 onChange={e => onChange({ ...value, available: e.target.checked, sourceType: e.target.checked && value.sourceType === 'NONE' ? 'MANUAL_OBSERVATION' : value.sourceType })}
 />
 Source available (leave unchecked to record it as unavailable — never invent a date or condition)
 </label>
 <label className={labelCls}>Description
 <textarea aria-label={`${title} description`} className={textareaCls} rows={2} value={value.description} disabled={disabled}
 onChange={e => onChange({ ...value, description: e.target.value })} />
 </label>
 {value.available && (
 <>
 <label className={labelCls}>Source type
 <select aria-label={`${title} source type`} className={selectCls} value={value.sourceType} disabled={disabled}
 onChange={e => onChange({ ...value, sourceType: e.target.value })}>
 {Object.entries(SOURCE_TYPE_LABELS).filter(([key]) => key !== 'NONE').map(([key, label]) => (
 <option key={key} value={key}>{label}</option>
 ))}
 </select></label>
 <label className={labelCls}>Source record id (required for document / plan / record / instruction / event sources)
 <input aria-label={`${title} source id`} className={inputCls} value={value.sourceId} disabled={disabled}
 onChange={e => onChange({ ...value, sourceId: e.target.value })} />
 </label>
 <label className={labelCls}>Source label
 <input aria-label={`${title} source label`} className={inputCls} value={value.sourceLabel} disabled={disabled}
 onChange={e => onChange({ ...value, sourceLabel: e.target.value })} />
 </label>
 <label className={labelCls}>Observed date
 <input aria-label={`${title} observed date`} type="date" className={inputCls} value={value.observedDate} disabled={disabled}
 onChange={e => onChange({ ...value, observedDate: e.target.value })} />
 </label>
 </>
 )}
 </fieldset>
 );
}

export function OutcomeAssessmentsPanel({
 packageId,
 tenant,
 scopeOptions,
}: {
 packageId?: string;
 tenant: TenantContext | null;
 scopeOptions?: ScopeOptions;
}) {
 const [items, setItems] = useState<ApiAssessment[]>([]);
 const [detail, setDetail] = useState<ApiAssessmentDetail | null>(null);
 const [form, setForm] = useState<FormState | null>(null);
 const [documents, setDocuments] = useState<ApiDocument[]>([]);
 const [confirmingSubmit, setConfirmingSubmit] = useState(false);
 const [decisionReason, setDecisionReason] = useState('');
 const [error, setError] = useState<string | null>(null);
 const [busy, setBusy] = useState(false);
 const [loading, setLoading] = useState(true);
 const [queueOnly, setQueueOnly] = useState(!packageId);
 const [followUpContext, setFollowUpContext] = useState<{
 id: string;
 eligibility: ApiFollowUpEligibility | null;
 lineage: ApiLineagePage | null;
 } | null>(null);
 const [followUpForm, setFollowUpForm] = useState<{
 parent: ApiAssessment;
 trigger: string;
 reason: string;
 sources: { type: string; id: string; label: string }[];
 } | null>(null);

 const load = useCallback(async () => {
 try {
 const { page } = await loadAssessments({
 packageId,
 status: queueOnly ? 'SUBMITTED' : undefined,
 limit: 100,
 });
 setItems(page.items);
 setError(null);
 } catch (loadError) {
 setError(apiErrorMessage(loadError));
 } finally {
 setLoading(false);
 }
 }, [packageId, queueOnly]);

 useEffect(() => {
 let cancelled = false;
 loadAssessments({ packageId, status: queueOnly ? 'SUBMITTED' : undefined, limit: 100 })
 .then(({ page }) => { if (!cancelled) { setItems(page.items); setError(null); setLoading(false); } })
 .catch((loadError: unknown) => {
 if (!cancelled) { setError(apiErrorMessage(loadError)); setLoading(false); }
 });
 return () => { cancelled = true; };
 }, [packageId, queueOnly]);

 const detailId = detail?.assessment.id;
 const detailStatus = detail?.assessment.status;
 const detailVersion = detail?.assessment.version;
 useEffect(() => {
 if (!detailId) return;
 let cancelled = false;
 Promise.all([
 loadFollowUpEligibility(detailId).catch(() => null),
 loadLineage(detailId).catch(() => null),
 ]).then(([eligibility, lineage]) => {
 if (!cancelled) setFollowUpContext({ id: detailId, eligibility, lineage });
 });
 return () => { cancelled = true; };
 }, [detailId, detailStatus, detailVersion]);
 const eligibility = followUpContext && followUpContext.id === detailId
 ? followUpContext.eligibility : null;
 const lineage = followUpContext && followUpContext.id === detailId
 ? followUpContext.lineage : null;

 const run = async (work: () => Promise<ApiAssessmentDetail | null>) => {
 setBusy(true);
 try {
 const next = await work();
 if (next) setDetail(next);
 setError(null);
 setConfirmingSubmit(false);
 await load();
 } catch (runError) {
 setError(apiErrorMessage(runError));
 } finally {
 setBusy(false);
 }
 };

 const openDetail = (id: string) => void run(async () => {
 const loaded = await loadDetail(id);
 setForm(null);
 return loaded;
 });

 const startCreate = () => {
 setDetail(null);
 setForm(emptyForm(scopeOptions?.plans[0]?.id ?? ''));
 void ensureTenantContext()
 .then(() => documentsApi.list(undefined))
 .then(setDocuments)
 .catch(() => setDocuments([]));
 };

 const startEdit = (target: ApiAssessmentDetail) => {
 setForm(formFromDetail(target));
 void ensureTenantContext()
 .then(() => documentsApi.list(undefined))
 .then(setDocuments)
 .catch(() => setDocuments([]));
 };

 const startFollowUp = (parent: ApiAssessment) => {
 setFollowUpForm({ parent, trigger: '', reason: '', sources: [] });
 setForm(null);
 };

 const submitFollowUp = async (): Promise<ApiAssessmentDetail> => {
 if (!followUpForm) throw new Error('No follow-up form is open');
 const sourceRefs: ApiFollowUpSourceRef[] = followUpForm.sources
 .filter(source => source.id.trim() !== '' || source.label.trim() !== '')
 .map(source => ({
 type: source.type as ApiFollowUpSourceRef['type'],
 id: source.type === 'MANUAL_OBSERVATION' ? null : source.id.trim() || null,
 label: source.label.trim() || null,
 }));
 const created = await createFollowUp(followUpForm.parent.id, {
 followUpTrigger: followUpForm.trigger as FollowUpTrigger,
 followUpReason: followUpForm.reason.trim(),
 followUpSourceRefs: sourceRefs,
 content: {},
 });
 setFollowUpForm(null);
 startEdit(created);
 return created;
 };

 /** Saves the draft, then syncs M3.12 evidence links to the selected documents. */
 const saveDraft = async (): Promise<ApiAssessmentDetail> => {
 if (!form || (!packageId && !form.isFollowUp)) throw new Error('No assessment form is open');
 const content = contentFromForm(form);
 const scopeRefs = scopeRefsFromForm(form);
 let saved = detail && detail.assessment.status === 'DRAFT'
 ? await updateDraft(detail.assessment.id, {
 expectedVersion: detail.assessment.version,
 scopeType: form.scopeType, scopeRefs, content,
 })
 : await createAssessment({
 packageId: packageId as string, executionPlanId: form.executionPlanId,
 scopeType: form.scopeType, scopeRefs, content,
 });
 const selected = new Set(form.evidence.map(item => item.documentId));
 for (const link of saved.evidence) {
 if (!selected.has(link.documentId)) {
 await documentsApi.unlink(link.documentId, link.linkId);
 }
 }
 const linked = new Set(saved.evidence.map(item => item.documentId));
 for (const item of form.evidence) {
 if (!linked.has(item.documentId)) {
 await documentsApi.link(item.documentId, 'OUTCOME_ASSESSMENT', saved.assessment.id);
 }
 }
 saved = await loadDetail(saved.assessment.id);
 setForm(formFromDetail(saved));
 return saved;
 };

 const assessment = detail?.assessment;
 const isAssessor = assessment !== undefined && tenant !== null && assessment.assessorUserId === tenant.userId;
 const canDecide = assessment !== undefined && assessment.status === 'SUBMITTED'
 && isManager(tenant) && tenant !== null
 && assessment.submittedByUserId !== tenant.userId
 && assessment.assessorUserId !== tenant.userId;

 const scopeChoices = form === null ? [] : form.scopeType === 'REMEDIATION_OUTCOME'
 ? (scopeOptions?.remediation ?? []).map(item => ({
 id: item.planId, label: `${item.title} — ${item.status}`,
 }))
 : form.scopeType === 'MONITORING_OUTCOME'
 ? (scopeOptions?.monitoring ?? []).map(item => ({
 id: item.recordId, label: `${item.label} — ${item.status}`,
 }))
 : (scopeOptions?.instructions ?? [])
 .filter(item => item.planId === form.executionPlanId)
 .map(item => ({ id: item.id, label: `${item.label} — ${item.status}` }));

 return (
 <div className="mt-8">
 <div className="flex flex-wrap items-center justify-between gap-3">
 <h3 className="text-sm font-semibold text-text-primary m-0">
 {packageId ? 'Outcome evidence & effectiveness assessment' : 'Effectiveness review queue'}
 </h3>
 <div className="flex gap-2">
 {!packageId && (
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => { setQueueOnly(!queueOnly); setLoading(true); }}>
 {queueOnly ? 'Show all assessments' : 'Show pending queue'}
 </Button>
 )}
 {packageId && scopeOptions && scopeOptions.plans.length > 0 && (
 <Button type="button" variant="outline" size="sm" disabled={busy} onClick={startCreate}>
 New assessment
 </Button>
 )}
 <Button type="button" variant="outline" size="sm" disabled={busy || loading}
 onClick={() => void load()}>
 Refresh
 </Button>
 </div>
 </div>
 <p className="text-sm text-text-secondary mt-1">{ASSESSMENT_NOTICE}</p>
 {loading && <p className="text-sm text-text-secondary mt-2">Loading outcome assessments…</p>}
 {error && <p className="text-sm text-risk-critical mt-2">{error}</p>}
 {!loading && items.length === 0 && !form && (
 <p className="text-sm text-text-secondary mt-2">
 {queueOnly && !packageId
 ? 'No outcome assessment is awaiting independent review.'
 : 'No outcome assessment exists yet. Approval and execution alone never establish effectiveness.'}
 </p>
 )}
 {items.length > 0 && (
 <div className="mt-3">
 <DataTable
 caption={queueOnly && !packageId ? 'Effectiveness review queue' : 'Outcome assessments'}
 columns={[
 {
 key: 'package',
 header: 'Package',
 render: (item) => (
 <span>
 <span className="block font-semibold text-text-primary">{item.packageTitle}</span>
 <span className="block text-xs text-text-secondary mt-1">
 {SCOPE_LABELS[item.scopeType] ?? item.scopeType} · approved submission
 #{item.approvedSubmissionVersion}
 {item.submissionVersion > 0 ? ` · assessment submission #${item.submissionVersion}` : ''}
 </span>
 {item.parentAssessmentId && (
 <span className="block text-xs text-text-secondary mt-1">
 Follow-up of assessment{' '}
 <ReferenceId value={item.parentAssessmentId} label={`${item.parentAssessmentId.slice(0, 8)}…`} />
 {' '}submission #{item.parentSubmissionVersion} · trigger{' '}
 {item.followUpTrigger ? FOLLOW_UP_TRIGGER_LABELS[item.followUpTrigger] : 'not recorded'}
 {item.followUpReason ? ` — ${item.followUpReason}` : ''}
 {item.content.comparison?.changed
 ? ` · what changed: ${item.content.comparison.changed}` : ''}
 {item.status === 'SUBMITTED'
 ? ' · pending independent review — the earlier approved conclusion still stands'
 : ''}
 </span>
 )}
 {item.followUpCount > 0 && (
 <span className="block text-xs text-text-secondary mt-1">
 {item.followUpCount} follow-up reassessment(s) revisit this assessment; this record is
 unchanged by them.
 </span>
 )}
 {(item.content.limitations ?? []).length > 0 && (
 <span className="block text-xs text-text-secondary mt-1">
 Limitations: {(item.content.limitations ?? []).map(code => LIMITATION_LABELS[code] ?? code).join(', ')}
 {item.content.limitationNote ? ` — ${item.content.limitationNote}` : ''}
 </span>
 )}
 </span>
 ),
 },
 { key: 'status', header: 'Status', render: (item) => statusMark(item) },
 {
 key: 'effectiveness',
 header: 'Effectiveness',
 render: (item) => (
 <span className="text-xs text-text-secondary">
 <span className="block">
 Observed {item.observedClassification ? OBSERVED_LABELS[item.observedClassification] : 'not recorded'}
 {' '}· proposed conclusion {item.conclusion ? CONCLUSION_LABELS[item.conclusion] : 'not recorded'}
 </span>
 {item.status === 'APPROVED' && item.conclusion && (
 <span className="block mt-1">
 Approved conclusion {CONCLUSION_LABELS[item.conclusion]} by{' '}
 {userLabel(item.latestDecidedByUserId, tenant)} at {formatInstant(item.latestDecidedAt)}
 </span>
 )}
 <span className="block mt-1">Causal attribution NOT ESTABLISHED</span>
 </span>
 ),
 },
 {
 key: 'assessor',
 header: 'Assessor',
 render: (item) => (
 <span className="text-xs text-text-secondary">
 {userLabel(item.assessorUserId, tenant)}
 {item.submittedByUserId
 ? ` · submitted by ${userLabel(item.submittedByUserId, tenant)} at ${formatInstant(item.submittedAt)}`
 : ''}
 </span>
 ),
 },
 {
 key: 'evidence',
 header: 'Evidence documents',
 numeric: true,
 render: (item) => <span className="font-mono">{item.evidenceCount}</span>,
 },
 {
 key: 'detail',
 header: 'Detail',
 render: (item) => (
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => openDetail(item.id)}>
 {assessment?.id === item.id ? 'Reload detail & history' : 'Open detail & history'}
 </Button>
 ),
 },
 ]}
 rows={items}
 rowKey={(item) => item.id}
 />
 </div>
 )}

 {followUpForm && (
 <section aria-label="Start follow-up reassessment" className="border border-border bg-surface rounded-md p-4 mt-3">
 <h4 className="text-sm font-semibold text-text-primary m-0">
 Start follow-up reassessment
 </h4>
 <p className="text-xs text-text-secondary mt-1 mb-0">{FOLLOW_UP_NOTICE}</p>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Parent: {followUpForm.parent.packageTitle} · assessment{' '}
 <ReferenceId value={followUpForm.parent.id} label={`${followUpForm.parent.id.slice(0, 8)}…`} />
 {' '}submission #{followUpForm.parent.submissionVersion}
 {' '}· {STATUS_LABELS[followUpForm.parent.status]}
 {followUpForm.parent.conclusion
 ? ` · conclusion ${CONCLUSION_LABELS[followUpForm.parent.conclusion]}` : ''}
 {' '}· scope {SCOPE_LABELS[followUpForm.parent.scopeType]} (inherited exactly, with the
 package, approved version, and execution plan). Evidence is not copied — you will select
 it deliberately in the draft.
 </p>
 {eligibility && eligibility.reasons.length > 0 && (
 <p className="text-xs text-text-secondary mt-1 mb-0">
 {eligibility.reasons.join(' ')}
 </p>
 )}
 <label className={labelCls}>Follow-up trigger (the trigger alone never means the outcome changed)
 <select aria-label="Follow-up trigger" className={selectCls} value={followUpForm.trigger}
 onChange={e => setFollowUpForm({ ...followUpForm, trigger: e.target.value })}>
 <option value="">Select why this conclusion is being revisited</option>
 {Object.entries(FOLLOW_UP_TRIGGER_LABELS).map(([key, label]) => (
 <option key={key} value={key}>{label}</option>
 ))}
 </select></label>
 <label className={labelCls}>Reason (required, bounded; for a rejected or changes-requested
 parent, state explicitly what that decision means for this reassessment)
 <textarea aria-label="Follow-up reason" className={textareaCls} rows={3}
 value={followUpForm.reason}
 onChange={e => setFollowUpForm({ ...followUpForm, reason: e.target.value })} />
 </label>
 <h5 className="text-xs font-semibold text-text-primary mt-4 mb-0">
 Source records behind the trigger (identified by explicit id; required for new-evidence,
 monitoring, previously-unavailable, and contradictory-evidence triggers)
 </h5>
 {followUpForm.sources.map((source, index) => (
 <div key={index} className="mt-2">
 <label className={labelCls}>Source type
 <select aria-label={`Follow-up source ${index + 1} type`} className={selectCls}
 value={source.type}
 onChange={e => setFollowUpForm({
 ...followUpForm,
 sources: followUpForm.sources.map((item, i) => i === index
 ? { ...item, type: e.target.value } : item),
 })}>
 {Object.entries(SOURCE_TYPE_LABELS).filter(([key]) => key !== 'NONE').map(([key, label]) => (
 <option key={key} value={key}>{label}</option>
 ))}
 </select></label>
 {source.type !== 'MANUAL_OBSERVATION' ? (
 <label className={labelCls}>Source record id
 <input aria-label={`Follow-up source ${index + 1} id`} className={inputCls}
 value={source.id}
 onChange={e => setFollowUpForm({
 ...followUpForm,
 sources: followUpForm.sources.map((item, i) => i === index
 ? { ...item, id: e.target.value } : item),
 })} />
 </label>
 ) : (
 <label className={labelCls}>Manual observation label (user-reported)
 <input aria-label={`Follow-up source ${index + 1} label`} className={inputCls}
 value={source.label}
 onChange={e => setFollowUpForm({
 ...followUpForm,
 sources: followUpForm.sources.map((item, i) => i === index
 ? { ...item, label: e.target.value } : item),
 })} />
 </label>
 )}
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => setFollowUpForm({
 ...followUpForm,
 sources: followUpForm.sources.filter((_, i) => i !== index),
 })}>
 Remove source
 </Button>
 </div>
 ))}
 <div className="flex flex-wrap gap-2 mt-3">
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => setFollowUpForm({
 ...followUpForm,
 sources: [...followUpForm.sources, { type: 'DOCUMENT', id: '', label: '' }],
 })}>
 Add source record
 </Button>
 <Button type="button" size="sm"
 disabled={busy || followUpForm.trigger === '' || followUpForm.reason.trim() === ''}
 onClick={() => void run(submitFollowUp)}>
 Create follow-up draft
 </Button>
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => setFollowUpForm(null)}>
 Cancel
 </Button>
 </div>
 <p className="text-xs text-text-secondary mt-2 mb-0">
 The draft is saved on the server and stays recoverable from the list above until you
 submit or withdraw it. Creating it changes nothing about the parent.
 </p>
 </section>
 )}

 {form && (packageId || form.isFollowUp) && (
 <section aria-label="Assessment form" className="border border-border bg-surface rounded-md p-4 mt-3">
 <h4 className="text-sm font-semibold text-text-primary m-0">
 {form.isFollowUp
 ? 'Follow-up reassessment draft'
 : detail?.assessment.status === 'DRAFT' ? 'Edit draft assessment' : 'New outcome assessment'}
 </h4>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Bound to this package's exact approved version and the selected execution plan. Scope is
 explicit record ids only — nothing is matched by text. A failed or unexecuted instruction
 can be assessed, but never as a successful outcome.
 </p>
 {form.isFollowUp && detail?.parent && (
 <p className="text-xs text-text-secondary mt-2 mb-0">
 Inherited parent context: package approved submission
 #{detail.assessment.approvedSubmissionVersion} · plan{' '}
 {detail.assessment.executionPlanId.slice(0, 8)}… · scope{' '}
 {SCOPE_LABELS[detail.assessment.scopeType]} (
 {detail.assessment.scopeRefs.map(ref => `${ref.type} ${ref.id.slice(0, 8)}…`).join(', ')})
 {' '}· trigger {detail.assessment.followUpTrigger
 ? FOLLOW_UP_TRIGGER_LABELS[detail.assessment.followUpTrigger] : 'not recorded'}
 {' '}— {detail.assessment.followUpReason ?? 'no reason recorded'}. The parent conclusion
 is not inherited: record your own observation and conclusion below.
 </p>
 )}
 {!form.isFollowUp && (<>
 <label className={labelCls}>Execution plan
 <select aria-label="Execution plan" className={selectCls} value={form.executionPlanId}
 disabled={detail !== null && detail.assessment.status === 'DRAFT'}
 onChange={e => setForm({ ...form, executionPlanId: e.target.value, scopeIds: [] })}>
 {(scopeOptions?.plans ?? []).map(plan => (
 <option key={plan.id} value={plan.id}>
 Plan {plan.id.slice(0, 8)}… — {plan.status}, approved submission #{plan.approvedSubmissionVersion}
 </option>
 ))}
 </select></label>
 <label className={labelCls}>Scope
 <select aria-label="Assessment scope" className={selectCls} value={form.scopeType}
 onChange={e => setForm({ ...form, scopeType: e.target.value as ScopeType, scopeIds: [] })}>
 {Object.entries(SCOPE_LABELS).map(([key, label]) => (
 <option key={key} value={key}>{label}</option>
 ))}
 </select></label>
 <div className="mt-2">
 <p className="text-xs text-text-secondary m-0">
 Scoped records{form.scopeType === 'INSTRUCTION_GROUP' ? ' (select at least two)' : ' (select exactly one)'}:
 </p>
 {scopeChoices.length === 0 && (
 <p className="text-xs text-text-secondary mt-1 mb-0">
 No explicitly linked record of this scope exists for the selected plan.
 </p>
 )}
 {scopeChoices.map(choice => (
 <label key={choice.id} className="flex items-center gap-2 text-sm text-text-secondary mt-1">
 <input
 type={form.scopeType === 'INSTRUCTION_GROUP' ? 'checkbox' : 'radio'}
 name="assessment-scope"
 checked={form.scopeIds.includes(choice.id)}
 onChange={e => setForm({
 ...form,
 scopeIds: form.scopeType === 'INSTRUCTION_GROUP'
 ? (e.target.checked ? [...form.scopeIds, choice.id] : form.scopeIds.filter(id => id !== choice.id))
 : [choice.id],
 })}
 />
 {choice.label} <span className="text-xs font-mono">({choice.id.slice(0, 8)}…)</span>
 </label>
 ))}
 </div>
 </>)}
 <label className={labelCls}>Observed outcome
 <select aria-label="Observed outcome" className={selectCls} value={form.observedClassification}
 onChange={e => setForm({ ...form, observedClassification: e.target.value })}>
 <option value="">Select what was observed</option>
 {Object.entries(OBSERVED_LABELS).map(([key, label]) => (
 <option key={key} value={key}>{label}</option>
 ))}
 </select></label>
 <label className={labelCls}>Observation explanation (human explanation; storage never verifies it)
 <textarea aria-label="Observation explanation" className={textareaCls} rows={3}
 value={form.observedExplanation}
 onChange={e => setForm({ ...form, observedExplanation: e.target.value })} />
 </label>
 <SourceFields title="Baseline" value={form.baseline} disabled={busy}
 onChange={baseline => setForm({ ...form, baseline })} />
 <SourceFields title="Current" value={form.current} disabled={busy}
 onChange={current => setForm({ ...form, current })} />
 <label className="flex items-center gap-2 text-sm text-text-secondary mt-3">
 <input type="checkbox" checked={form.comparisonSupported}
 onChange={e => setForm({ ...form, comparisonSupported: e.target.checked })} />
 The baseline and current sources support a like-for-like comparison
 </label>

 <h5 className="text-xs font-semibold text-text-primary mt-4 mb-0">
 Evidence — existing documents only (no duplicate upload; presence is never proof)
 </h5>
 {documents.length === 0 && (
 <p className="text-xs text-text-secondary mt-1 mb-0">
 No documents are available to select. Upload evidence in the Documents workspace first.
 </p>
 )}
 {documents.map(document => {
 const selected = form.evidence.find(item => item.documentId === document.id);
 return (
 <div key={document.id} className="mt-2">
 <label className="flex items-center gap-2 text-sm text-text-secondary">
 <input type="checkbox" checked={selected !== undefined}
 onChange={e => setForm({
 ...form,
 evidence: e.target.checked
 ? [...form.evidence, { documentId: document.id, source: '', why: '' }]
 : form.evidence.filter(item => item.documentId !== document.id),
 })} />
 {document.fileName} ({document.processingStatus}
 {document.processingStatus === 'Ready' ? ', available' : ', not available'})
 </label>
 {selected && (
 <div className="ml-6">
 <label className={labelCls}>Evidence source
 <input aria-label={`Evidence source for ${document.fileName}`} className={inputCls}
 value={selected.source}
 onChange={e => setForm({
 ...form,
 evidence: form.evidence.map(item => item.documentId === document.id
 ? { ...item, source: e.target.value } : item),
 })} />
 </label>
 <label className={labelCls}>Why this document supports the observation
 <input aria-label={`Evidence reason for ${document.fileName}`} className={inputCls}
 value={selected.why}
 onChange={e => setForm({
 ...form,
 evidence: form.evidence.map(item => item.documentId === document.id
 ? { ...item, why: e.target.value } : item),
 })} />
 </label>
 </div>
 )}
 </div>
 );
 })}

 <h5 className="text-xs font-semibold text-text-primary mt-4 mb-0">Limitations</h5>
 {Object.entries(LIMITATION_LABELS).map(([code, label]) => (
 <label key={code} className="flex items-center gap-2 text-sm text-text-secondary mt-1">
 <input type="checkbox" checked={form.limitations.includes(code)}
 onChange={e => setForm({
 ...form,
 limitations: e.target.checked
 ? [...form.limitations, code]
 : form.limitations.filter(item => item !== code),
 })} />
 {label}
 </label>
 ))}
 <label className={labelCls}>Limitation note
 <textarea aria-label="Limitation note" className={textareaCls} rows={2}
 value={form.limitationNote}
 onChange={e => setForm({ ...form, limitationNote: e.target.value })} />
 </label>

 <label className={labelCls}>Proposed effectiveness conclusion (proposed until independently reviewed)
 <select aria-label="Proposed conclusion" className={selectCls} value={form.conclusion}
 onChange={e => setForm({ ...form, conclusion: e.target.value })}>
 <option value="">Select the proposed conclusion</option>
 {Object.entries(CONCLUSION_LABELS).map(([key, label]) => (
 <option key={key} value={key}>{label}</option>
 ))}
 </select></label>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Effective / partially effective require a documented positive change, available baseline
 and current sources, a supported comparison, and available evidence. Unsupported
 conclusions are refused by the backend — never silently downgraded. Instruction success
 alone is never effectiveness.
 </p>
 {form.conclusion === 'PARTIALLY_EFFECTIVE' && (
 <label className={labelCls}>Remaining gap
 <textarea aria-label="Remaining gap" className={textareaCls} rows={2}
 value={form.remainingGap}
 onChange={e => setForm({ ...form, remainingGap: e.target.value })} />
 </label>
 )}
 <label className={labelCls}>Conclusion explanation
 <textarea aria-label="Conclusion explanation" className={textareaCls} rows={3}
 value={form.conclusionExplanation}
 onChange={e => setForm({ ...form, conclusionExplanation: e.target.value })} />
 </label>
 {form.isFollowUp && (
 <>
 <h5 className="text-xs font-semibold text-text-primary mt-4 mb-0">
 Structured comparison with the parent assessment (required before submission;
 human-written, never auto-generated — newer is not automatically better)
 </h5>
 <label className={labelCls}>New information since the parent assessment
 <textarea aria-label="Comparison new information" className={textareaCls} rows={2}
 value={form.comparisonNewInformation}
 onChange={e => setForm({ ...form, comparisonNewInformation: e.target.value })} />
 </label>
 <label className={labelCls}>What changed
 <textarea aria-label="Comparison changed" className={textareaCls} rows={2}
 value={form.comparisonChanged}
 onChange={e => setForm({ ...form, comparisonChanged: e.target.value })} />
 </label>
 <label className={labelCls}>What is unchanged
 <textarea aria-label="Comparison unchanged" className={textareaCls} rows={2}
 value={form.comparisonUnchanged}
 onChange={e => setForm({ ...form, comparisonUnchanged: e.target.value })} />
 </label>
 <label className={labelCls}>What remains unknown
 <textarea aria-label="Comparison unknown" className={textareaCls} rows={2}
 value={form.comparisonUnknown}
 onChange={e => setForm({ ...form, comparisonUnknown: e.target.value })} />
 </label>
 <label className={labelCls}>Why this justifies revisiting the conclusion
 <textarea aria-label="Comparison justification" className={textareaCls} rows={2}
 value={form.comparisonJustification}
 onChange={e => setForm({ ...form, comparisonJustification: e.target.value })} />
 </label>
 </>
 )}
 <p className="text-xs text-text-secondary mt-2 mb-0">
 Causal attribution: <span className="font-semibold text-text-primary">NOT ESTABLISHED</span> — a change after the decision is not
 established as caused by it.
 </p>
 <div className="flex flex-wrap gap-2 mt-3">
 <Button type="button" size="sm" disabled={busy}
 onClick={() => void run(saveDraft)}>
 Save draft
 </Button>
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => { setForm(null); setConfirmingSubmit(false); }}>
 Close form
 </Button>
 </div>
 </section>
 )}

 {detail && assessment && (
 <section aria-label="Assessment detail" className="border border-border bg-surface rounded-md p-4 mt-3">
 <h4 className="text-sm font-semibold text-text-primary m-0">
 Assessment detail {statusMark(assessment)}
 </h4>
 <div className="mt-3">
 <MetadataList items={[
 { term: 'Package', value: assessment.packageTitle },
 { term: 'Approved submission', value: <span className="font-mono">#{assessment.approvedSubmissionVersion}</span> },
 {
 term: 'Execution plan',
 value: <ReferenceId value={assessment.executionPlanId} label={`${assessment.executionPlanId.slice(0, 8)}…`} />,
 },
 {
 term: 'Scope',
 value: `${SCOPE_LABELS[assessment.scopeType]} (${assessment.scopeRefs.map(ref => `${ref.type} ${ref.id.slice(0, 8)}…`).join(', ')})`,
 },
 { term: 'Assessor', value: userLabel(assessment.assessorUserId, tenant) },
 ...(assessment.supersedesAssessmentId ? [{
 term: 'Corrects earlier assessment',
 value: (
 <ReferenceId
 value={assessment.supersedesAssessmentId}
 label={`${assessment.supersedesAssessmentId.slice(0, 8)}…`}
 />
 ),
 }] : []),
 ]} />
 </div>
 <p className="text-sm text-text-secondary mt-2 mb-0">
 Observed: <span className="font-semibold text-text-primary">{assessment.observedClassification
 ? OBSERVED_LABELS[assessment.observedClassification] : 'not recorded'}</span>
 {assessment.content.observedExplanation ? ` — ${assessment.content.observedExplanation}` : ''}
 </p>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Baseline: {assessment.content.baseline?.available
 ? `${assessment.content.baseline.description ?? ''} (${SOURCE_TYPE_LABELS[assessment.content.baseline.sourceType ?? ''] ?? assessment.content.baseline.sourceType}, observed ${assessment.content.baseline.observedDate ?? 'date not recorded'})`
 : 'unavailable (explicit)'}
 {' '}· Current: {assessment.content.current?.available
 ? `${assessment.content.current.description ?? ''} (${SOURCE_TYPE_LABELS[assessment.content.current.sourceType ?? ''] ?? assessment.content.current.sourceType}, observed ${assessment.content.current.observedDate ?? 'date not recorded'})`
 : 'unavailable (explicit)'}
 {' '}· comparison {assessment.content.comparisonSupported ? 'supported' : 'not supported'}
 </p>
 <p className="text-sm text-text-secondary mt-2 mb-0">
 {assessment.status === 'APPROVED' ? 'Approved' : 'Proposed'} conclusion:{' '}
 <span className="font-semibold text-text-primary">{assessment.conclusion ? CONCLUSION_LABELS[assessment.conclusion] : 'not recorded'}</span>
 {assessment.content.conclusionExplanation ? ` — ${assessment.content.conclusionExplanation}` : ''}
 {assessment.content.remainingGap ? ` Remaining gap: ${assessment.content.remainingGap}` : ''}
 </p>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Limitations: {(assessment.content.limitations ?? []).length > 0
 ? (assessment.content.limitations ?? []).map(code => LIMITATION_LABELS[code] ?? code).join(', ')
 : 'none recorded'}
 {assessment.content.limitationNote ? ` — ${assessment.content.limitationNote}` : ''}
 {' '}· causal attribution <span className="font-semibold text-text-primary">NOT ESTABLISHED</span>
 </p>
 <h5 className="text-xs font-semibold text-text-primary mt-3 mb-0">Evidence</h5>
 {detail.evidence.length === 0 && (
 <p className="text-xs text-text-secondary mt-1 mb-0">No evidence document is linked.</p>
 )}
 {detail.evidence.map(item => {
 const note = (assessment.content.evidenceNotes ?? [])
 .find(candidate => candidate.documentId === item.documentId);
 return (
 <p key={item.linkId} className="text-xs text-text-secondary mt-1 mb-0">
 {item.fileName} ({item.fileType}, {item.fileSize} bytes) ·{' '}
 {item.available ? 'available' : `not available (${item.processingStatus})`}
 {item.sha256
 ? <> · SHA-256 <span className="font-mono">{item.sha256.slice(0, 16)}…</span></>
 : ''}
 {note ? ` · source: ${note.source} · why: ${note.why}` : ' · no source/reason recorded'}
 </p>
 );
 })}

 {detail.parent && (
 <div className="mt-4">
 <h5 className="text-xs font-semibold text-text-primary m-0">
 Follow-up comparison — previously assessed vs this reassessment
 </h5>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Parent assessment{' '}
 <ReferenceId value={detail.parent.parent.id} label={`${detail.parent.parent.id.slice(0, 8)}…`} />
 {' '}submission
 #{assessment.parentSubmissionVersion} by{' '}
 {userLabel(detail.parent.pinnedVersion?.submittedByUserId
 ?? detail.parent.parent.assessorUserId, tenant)} at{' '}
 {formatInstant(detail.parent.pinnedVersion?.submittedAt ?? null)}
 {detail.parent.pinnedDecision
 ? ` · ${DECISION_LABELS[detail.parent.pinnedDecision.decisionType]} by ${userLabel(detail.parent.pinnedDecision.decidedByUserId, tenant)} at ${formatInstant(detail.parent.pinnedDecision.decidedAt)}${detail.parent.pinnedDecision.reason ? ` — ${detail.parent.pinnedDecision.reason}` : ''}`
 : ' · parent decision unavailable'}
 {' '}· trigger {assessment.followUpTrigger
 ? FOLLOW_UP_TRIGGER_LABELS[assessment.followUpTrigger] : 'not recorded'}
 {' '}— {assessment.followUpReason ?? 'no reason recorded'}
 {assessment.followUpSourceRefs.length > 0
 ? ` · sources ${assessment.followUpSourceRefs.map(ref => ref.type === 'MANUAL_OBSERVATION' ? `manual observation (${ref.label ?? 'unlabelled'})` : `${SOURCE_TYPE_LABELS[ref.type] ?? ref.type} ${(ref.id ?? '').slice(0, 8)}…`).join(', ')}`
 : ' · no trigger source records identified'}
 </p>
 <div className="mt-2">
 <DataTable
 caption="Follow-up comparison — previously assessed vs this reassessment"
 columns={[
 { key: 'aspect', header: 'Aspect', render: (row) => <span className="text-text-primary">{row.aspect}</span> },
 {
 key: 'previous',
 header: `Previously assessed (parent submission #${assessment.parentSubmissionVersion})`,
 render: (row) => <span className="text-text-secondary">{row.previous}</span>,
 },
 {
 key: 'current',
 header: 'This follow-up',
 render: (row) => <span className="text-text-secondary">{row.current}</span>,
 },
 ]}
 rows={([
 ['Observation',
 detail.parent.pinnedVersion
 ? `${OBSERVED_LABELS[detail.parent.pinnedVersion.observedClassification]} — ${detail.parent.pinnedVersion.content.observedExplanation ?? 'no explanation recorded'}`
 : 'unavailable',
 assessment.observedClassification
 ? `${OBSERVED_LABELS[assessment.observedClassification]} — ${assessment.content.observedExplanation ?? 'no explanation recorded'}`
 : 'not recorded yet'],
 ['Effectiveness conclusion',
 detail.parent.pinnedVersion
 ? `${CONCLUSION_LABELS[detail.parent.pinnedVersion.conclusion]} — ${detail.parent.pinnedVersion.content.conclusionExplanation ?? 'no explanation recorded'}${detail.parent.pinnedDecision?.decisionType === 'APPROVED' ? ' (approved conclusion)' : ` (not approved: ${detail.parent.pinnedDecision ? DECISION_LABELS[detail.parent.pinnedDecision.decisionType] : 'decision unavailable'})`}`
 : 'unavailable',
 assessment.conclusion
 ? `${CONCLUSION_LABELS[assessment.conclusion]} — ${assessment.content.conclusionExplanation ?? 'no explanation recorded'}${assessment.status === 'APPROVED' ? ' (approved conclusion)' : ' (proposed, not approved)'}`
 : 'not recorded yet'],
 ['Baseline source',
 detail.parent.pinnedVersion?.content.baseline?.available
 ? `${detail.parent.pinnedVersion.content.baseline.description ?? ''} (observed ${detail.parent.pinnedVersion.content.baseline.observedDate ?? 'date not recorded'})`
 : 'unavailable (explicit)',
 assessment.content.baseline?.available
 ? `${assessment.content.baseline.description ?? ''} (observed ${assessment.content.baseline.observedDate ?? 'date not recorded'})`
 : 'unavailable (explicit)'],
 ['Current source',
 detail.parent.pinnedVersion?.content.current?.available
 ? `${detail.parent.pinnedVersion.content.current.description ?? ''} (observed ${detail.parent.pinnedVersion.content.current.observedDate ?? 'date not recorded'})`
 : 'unavailable (explicit)',
 assessment.content.current?.available
 ? `${assessment.content.current.description ?? ''} (observed ${assessment.content.current.observedDate ?? 'date not recorded'})`
 : 'unavailable (explicit)'],
 ['Evidence documents',
 detail.parent.pinnedVersion
 ? (detail.parent.pinnedVersion.evidenceRefs.map(ref => ref.fileName).join(', ') || 'none')
 : 'unavailable',
 detail.evidence.map(item => item.fileName).join(', ') || 'none selected yet'],
 ['Limitations',
 (detail.parent.pinnedVersion?.content.limitations ?? []).length > 0
 ? (detail.parent.pinnedVersion?.content.limitations ?? []).map(code => LIMITATION_LABELS[code] ?? code).join(', ')
 : 'none recorded',
 (assessment.content.limitations ?? []).length > 0
 ? (assessment.content.limitations ?? []).map(code => LIMITATION_LABELS[code] ?? code).join(', ')
 : 'none recorded'],
 ] as [string, string, string][]).map(([aspect, previous, current]) => ({ aspect, previous, current }))}
 rowKey={(row) => row.aspect}
 />
 </div>
 {detail.evidenceComparison && (
 <p className="text-xs text-text-secondary mt-2 mb-0">
 Evidence selection (deliberate, never auto-copied): retained{' '}
 {detail.evidenceComparison.retainedDocumentIds.length} of{' '}
 {detail.evidenceComparison.parentEvidenceDocumentIds.length} parent document(s), added{' '}
 {detail.evidenceComparison.addedDocumentIds.length} new, not retained{' '}
 {detail.evidenceComparison.notRetainedDocumentIds.length}.
 </p>
 )}
 {assessment.content.comparison ? (
 <div className="text-xs text-text-secondary mt-2">
 <p className="m-0">New information: {assessment.content.comparison.newInformation ?? 'not recorded'}</p>
 <p className="m-0 mt-1">Changed: {assessment.content.comparison.changed ?? 'not recorded'}
 {' '}· Unchanged: {assessment.content.comparison.unchanged ?? 'not recorded'}
 {' '}· Unknown: {assessment.content.comparison.unknown ?? 'not recorded'}</p>
 <p className="m-0 mt-1">Why reassessment is justified:{' '}
 {assessment.content.comparison.justification ?? 'not recorded'}</p>
 </div>
 ) : (
 <p className="text-xs text-text-secondary mt-2 mb-0">
 Structured comparison not recorded yet — it is required before this follow-up can be
 submitted.
 </p>
 )}
 </div>
 )}

 {lineage && lineage.items.length > 1 && (
 <div className="mt-4">
 <h5 className="text-xs font-semibold text-text-primary m-0">Assessment lineage</h5>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Chronological parent/child history. Latest submitted and latest approved are labelled
 separately; a pending follow-up never displaces the latest approved conclusion.
 </p>
 <div className="mt-2">
 <DataTable
 caption="Assessment lineage"
 columns={[
 {
 key: 'record',
 header: 'Record',
 render: (item) => {
 const depth = lineageDepth(item, lineage.items);
 const labels = lineageLabels(item, lineage);
 return (
 <span style={{ marginLeft: `${depth * 16}px` }} className="inline-flex flex-wrap items-center gap-1.5">
 {depth > 0 ? '↳ ' : ''}
 <span className="font-mono text-xs">{formatInstant(item.createdAt)}</span>
 {labels.map(label => lineageLabelMark(label))}
 </span>
 );
 },
 },
 { key: 'status', header: 'Status', render: (item) => statusMark(item) },
 {
 key: 'conclusion',
 header: 'Conclusion',
 render: (item) => (item.conclusion
 ? `${item.status === 'APPROVED' ? 'Approved' : 'Proposed'} conclusion ${CONCLUSION_LABELS[item.conclusion]}`
 : 'No conclusion recorded'),
 },
 {
 key: 'people',
 header: 'Assessor / reviewer',
 render: (item) => (
 <span className="text-xs text-text-secondary">
 Assessor {userLabel(item.assessorUserId, tenant)}
 {item.latestDecidedByUserId
 ? ` · reviewer ${userLabel(item.latestDecidedByUserId, tenant)} at ${formatInstant(item.latestDecidedAt)}`
 : ''}
 </span>
 ),
 },
 {
 key: 'trigger',
 header: 'Follow-up trigger',
 render: (item) => (item.followUpTrigger
 ? FOLLOW_UP_TRIGGER_LABELS[item.followUpTrigger] : '—'),
 },
 {
 key: 'evidence',
 header: 'Evidence documents',
 numeric: true,
 render: (item) => <span className="font-mono">{item.evidenceCount}</span>,
 },
 {
 key: 'open',
 header: 'Open',
 render: (item) => (
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => openDetail(item.id)}>
 Open
 </Button>
 ),
 },
 ]}
 rows={lineage.items}
 rowKey={(item) => item.id}
 />
 </div>
 </div>
 )}

 {eligibility && (
 <div className="mt-3">
 {eligibility.eligible ? (
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => startFollowUp(assessment)}>
 Start follow-up reassessment
 </Button>
 ) : (
 <p className="text-xs text-text-secondary m-0">
 Follow-up not available: {eligibility.reasons.join(' ')}
 </p>
 )}
 {eligibility.eligible && eligibility.reasons.length > 0 && (
 <p className="text-xs text-text-secondary mt-1 mb-0">{eligibility.reasons.join(' ')}</p>
 )}
 </div>
 )}

 {isAssessor && assessment.status === 'DRAFT' && !form && (
 <div className="flex flex-wrap gap-2 mt-3">
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => startEdit(detail)}>
 Edit draft
 </Button>
 <Button type="button" size="sm" disabled={busy}
 onClick={() => setConfirmingSubmit(true)}>
 Submit for independent review
 </Button>
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => void run(() => withdrawAssessment(assessment.id, assessment.version))}>
 Withdraw
 </Button>
 </div>
 )}
 {isAssessor && (assessment.status === 'CHANGES_REQUESTED' || assessment.status === 'SUBMITTED') && (
 <div className="flex flex-wrap gap-2 mt-3">
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => void run(async () => {
 const revised = await reviseAssessment(assessment.id, assessment.version);
 startEdit(revised);
 return revised;
 })}>
 {assessment.status === 'CHANGES_REQUESTED'
 ? 'Revise into a corrected version'
 : 'Revise if sources changed (stale)'}
 </Button>
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => void run(() => withdrawAssessment(assessment.id, assessment.version))}>
 Withdraw
 </Button>
 </div>
 )}

 {confirmingSubmit && assessment.status === 'DRAFT' && (
 <div className="border border-border rounded-md p-3 mt-3">
 <h5 className="text-xs font-semibold text-text-primary m-0">Confirm submission</h5>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Scope {SCOPE_LABELS[assessment.scopeType]} (
 {assessment.scopeRefs.map(ref => `${ref.type} ${ref.id.slice(0, 8)}…`).join(', ')})
 {' '}· package approved submission #{assessment.approvedSubmissionVersion}
 {' '}· baseline {assessment.content.baseline?.available ? 'available' : 'unavailable'}
 {' '}· current {assessment.content.current?.available ? 'available' : 'unavailable'}
 {' '}· evidence {detail.evidence.map(item => item.fileName).join(', ') || 'none'}
 {' '}· proposed conclusion {assessment.conclusion
 ? CONCLUSION_LABELS[assessment.conclusion] : 'not recorded'}
 {' '}· limitations {(assessment.content.limitations ?? []).join(', ') || 'none'}
 {' '}· causal attribution NOT ESTABLISHED.
 </p>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Submitting freezes this exact version: content, scope, and evidence can no longer be
 edited, and an independent manager who is not you must decide it. If the source records
 change materially before the decision, the decision will be refused as stale and a
 corrected version will be required.
 </p>
 <div className="flex gap-2 mt-2">
 <Button type="button" size="sm" disabled={busy}
 onClick={() => void run(() => submitAssessment(assessment.id, assessment.version))}>
 Confirm and submit
 </Button>
 <Button type="button" variant="outline" size="sm" disabled={busy}
 onClick={() => setConfirmingSubmit(false)}>
 Cancel
 </Button>
 </div>
 </div>
 )}

 {assessment.status === 'SUBMITTED' && !canDecide && (
 <p className="text-xs text-text-secondary mt-3 mb-0">
 {tenant !== null && assessment.submittedByUserId === tenant.userId
 ? 'You submitted this assessment, so you cannot decide it. An independent manager must review it.'
 : 'Awaiting an independent manager review. Decision controls are shown only to an eligible reviewer.'}
 </p>
 )}
 {canDecide && (
 <div className="border border-border rounded-md p-3 mt-3">
 <h5 className="text-xs font-semibold text-text-primary m-0">
 Independent review of submission #{assessment.submissionVersion}
 </h5>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 {assessment.parentAssessmentId
 ? `Follow-up of assessment ${assessment.parentAssessmentId.slice(0, 8)}… submission #${assessment.parentSubmissionVersion} (trigger ${assessment.followUpTrigger ? FOLLOW_UP_TRIGGER_LABELS[assessment.followUpTrigger] : 'not recorded'}; what changed: ${assessment.content.comparison?.changed ?? 'not recorded'}). Approving it never rewrites the parent decision. `
 : ''}
 Submitted by {userLabel(assessment.submittedByUserId, tenant)} at{' '}
 {formatInstant(assessment.submittedAt)} · proposed conclusion{' '}
 {assessment.conclusion ? CONCLUSION_LABELS[assessment.conclusion] : 'not recorded'}
 {' '}· evidence {detail.evidence.length} document(s) · limitations{' '}
 {(assessment.content.limitations ?? []).join(', ') || 'none'}.
 Approving records your human conclusion only; it changes no operational record and
 establishes no causality. If sources changed since submission, the backend will refuse
 the decision as stale.
 </p>
 <label className={labelCls}>Reason (required to reject or request changes)
 <textarea aria-label="Decision reason" className={textareaCls} rows={2}
 value={decisionReason} onChange={e => setDecisionReason(e.target.value)} />
 </label>
 <div className="flex flex-wrap gap-2 mt-2">
 {(['APPROVED', 'REJECTED', 'CHANGES_REQUESTED'] as DecisionType[]).map(decisionType => (
 <Button key={decisionType} type="button" size="sm"
 variant={decisionType === 'APPROVED' ? 'primary' : 'outline'}
 disabled={busy || (decisionType !== 'APPROVED' && decisionReason.trim() === '')}
 onClick={() => void run(async () => {
 const decided = await decideAssessment(
 assessment.id, assessment.submissionVersion, decisionType,
 decisionReason.trim() || null);
 setDecisionReason('');
 return decided;
 })}>
 {DECISION_LABELS[decisionType]}
 </Button>
 ))}
 </div>
 </div>
 )}

 <h5 className="text-xs font-semibold text-text-primary mt-4 mb-0">
 History — submitted versions and decisions
 </h5>
 {detail.versions.length === 0 && detail.decisions.length === 0 && (
 <p className="text-xs text-text-secondary mt-1 mb-0">Nothing submitted yet.</p>
 )}
 {[
 ...detail.versions.map(version => ({
 at: version.submittedAt,
 key: `v-${version.id}`,
 text: `Submission #${version.submissionVersion} by ${userLabel(version.submittedByUserId, tenant)} at ${formatInstant(version.submittedAt)} — observed ${OBSERVED_LABELS[version.observedClassification]}, proposed ${CONCLUSION_LABELS[version.conclusion]}, evidence ${version.evidenceRefs.map(ref => ref.fileName).join(', ') || 'none'}, causal NOT ESTABLISHED.`,
 })),
 ...detail.decisions.map(decision => ({
 at: decision.decidedAt,
 key: `d-${decision.id}`,
 text: `${DECISION_LABELS[decision.decisionType]} submission #${decision.submissionVersion} by ${userLabel(decision.decidedByUserId, tenant)} at ${formatInstant(decision.decidedAt)}${decision.reason ? ` — ${decision.reason}` : ''}`,
 })),
 ].sort((a, b) => a.at.localeCompare(b.at)).map(entry => (
 <p key={entry.key} className="text-xs text-text-secondary m-0 py-1.5 border-b border-border-subtle">{entry.text}</p>
 ))}
 </section>
 )}
 </div>
 );
}
