// src/features/assessments/AnalystReviewWorkspace.tsx
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ArrowLeft, Check, ShieldAlert, UserCheck, X } from 'lucide-react';
import { Button, EmptyState } from '../../shared/ui/core';
import { PageHeader, SectionHeading, ReferenceId } from '../../shared/ui/ledger';
import { LatestRequestScope } from '../access-grants/latestRequest';
import { userLabel } from '../access-grants/service';
import {
 loadAssessments,
 loadAssessmentFindings,
 loadAssessmentVendors,
 decideAssessmentFinding,
 apiErrorMessage,
} from './service';
import type { ApiFinding, ApiFindingDecision } from './api';
import { FindingBadge, FindingCitation } from './finding-ui';
import { StatusBadge } from './AssessmentsWorkspace';
import {
 vendorNameMap,
 formatInstant,
 shortId,
 buildReviewQueue,
 applyDecisionToQueue,
 canSubmitDecision,
 FINDING_STATUS_BADGE,
 FINDING_TYPE_BADGE,
 SEVERITY_BADGE,
 type ReviewQueueItem,
} from './view';

/**
 * Analyst Review — connected to the real assessments backend (M3.3).
 * The queue is every undecided finding ('Draft' or 'Pending
 * Approval' — the exact set the server's decision update matches)
 * across the tenant's assessments (the API has no cross-assessment
 * findings endpoint, so the queue is assembled from the per-assessment reads),
 * each shown with its assessment and vendor context and its
 * server-verified citation. Decisions go through the existing
 * decideAssessmentFinding service — the only path to Approved or
 * Rejected. The backend enforces the decision rules and records the
 * decider; this UI invents no roles and offers a decision control
 * only for a finding that is still pending. Nothing is optimistic:
 * a finding leaves the queue only when the server returns its
 * decided view, which is then shown in the session's decided list.
 * There is no fixture or local fallback.
 */

export interface AnalystReviewWorkspaceProps {
 onBack: () => void;
 onOpenAssessment?: (assessmentId: string) => void;
}

interface DecidedReceipt {
 finding: ApiFinding;
 assessmentId: string;
 vendorName: string;
}

interface DecisionDraft {
 findingId: string;
 decision: ApiFindingDecision;
 reason: string;
}

export function AnalystReviewWorkspace({ onBack, onOpenAssessment }: AnalystReviewWorkspaceProps) {
 const [queue, setQueue] = useState<ReviewQueueItem[] | null>(null);
 const [decided, setDecided] = useState<DecidedReceipt[]>([]);
 const [loadError, setLoadError] = useState<string | null>(null);
 const [decidingId, setDecidingId] = useState<string | null>(null);
 const [draft, setDraft] = useState<DecisionDraft | null>(null);
 const [itemErrors, setItemErrors] = useState<Map<string, string>>(new Map());

 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();

 const load = useCallback(() => {
 const scope = scopeRef.current;
 if (!scope) return;
 const request = scope.begin();
 setLoadError(null);
 (async () => {
 const [result, vendorList] = await Promise.all([
 loadAssessments(undefined, request.signal),
 loadAssessmentVendors(request.signal),
 ]);
 const findingsLists = await Promise.all(
 result.assessments.map(a => loadAssessmentFindings(a.id, request.signal)),
 );
 const byAssessment = new Map(result.assessments.map((a, i) => [a.id, findingsLists[i]]));
 return { queue: buildReviewQueue(result.assessments, byAssessment, vendorNameMap(vendorList)) };
 })()
 .then(({ queue: built }) => {
 if (!request.isLatest()) return;
 setQueue(built);
 })
 .catch((error: unknown) => {
 if (!request.isLatest()) return;
 setLoadError(apiErrorMessage(error));
 });
 }, []);

 useEffect(() => { load(); }, [load]);
 useEffect(() => () => scopeRef.current?.abort(), []);

 const submitDecision = async (item: ReviewQueueItem) => {
 if (!draft || draft.findingId !== item.finding.id) return;
 // Duplicate/conflict guard: one decision in flight at a time, and
 // only for a finding that is still pending.
 if (!canSubmitDecision(decidingId, item.finding)) return;
 setDecidingId(item.finding.id);
 setItemErrors(prev => {
 const next = new Map(prev);
 next.delete(item.finding.id);
 return next;
 });
 try {
 const updated = await decideAssessmentFinding(
 item.assessmentId,
 item.finding.id,
 draft.decision,
 draft.reason.trim() === '' ? undefined : draft.reason.trim(),
 );
 // Server-confirmed: the returned view is the receipt, and only
 // now does the finding leave the queue.
 setDecided(prev => [{ finding: updated, assessmentId: item.assessmentId, vendorName: item.vendorName }, ...prev]);
 setQueue(prev => (prev === null ? prev : applyDecisionToQueue(prev, updated.id)));
 setDraft(null);
 // Refresh the queue from the server so it reflects every
 // confirmed decision, including any made elsewhere.
 load();
 } catch (error) {
 // The reviewer's context survives a failure: the draft and its
 // reason stay open on the item, with the error beside them.
 setItemErrors(prev => new Map(prev).set(item.finding.id, apiErrorMessage(error)));
 } finally {
 setDecidingId(null);
 }
 };

 const decidedIds = useMemo(() => new Set(decided.map(d => d.finding.id)), [decided]);
 const visibleQueue = queue?.filter(item => !decidedIds.has(item.finding.id)) ?? null;

 return (
 <div className="space-y-6 pb-28">
 <div className="flex items-center gap-3">
 <Button variant="secondary" size="sm" onClick={onBack}>
 <ArrowLeft aria-hidden="true" size={16} className="mr-1.5" /> Back to Portfolio
 </Button>
 </div>

 <PageHeader
 reference="Program"
 title="Analyst review"
 description="Findings awaiting a human decision across this tenant's assessments. Approving or rejecting is recorded by the server with your identity and the time — there is no automatic or AI-made decision here."
 />

 {queue === null && loadError && (
 <div className="border border-border bg-surface rounded-md p-4 space-y-3">
 <p className="text-sm font-semibold text-text-primary m-0">The review queue could not be loaded</p>
 <p className="text-sm text-text-secondary m-0">{loadError}</p>
 <Button variant="primary" size="sm" onClick={() => load()}>Retry</Button>
 </div>
 )}

 {queue !== null && loadError && (
 <div role="alert" className="rounded-md border border-status-warning/40 bg-status-warning/10 px-4 py-3 text-sm text-text-primary flex flex-wrap items-center justify-between gap-3">
 <span>The latest refresh failed ({loadError}). Showing the last successfully loaded data — it may be stale.</span>
 <Button variant="secondary" size="sm" onClick={() => load()}>Retry</Button>
 </div>
 )}

 {queue === null && !loadError && (
 <div className="border border-border bg-surface rounded-md p-4">
 <p role="status" className="text-sm text-text-secondary m-0">Loading the review queue…</p>
 </div>
 )}

 {visibleQueue !== null && visibleQueue.length === 0 && decided.length === 0 && (
 <EmptyState
 icon={UserCheck}
 title="No findings awaiting review"
 description="No finding in this tenant is currently awaiting review (Draft or Pending Approval). Findings appear here when an assessment's evidence comparison produces them."
 whatItIs="The human decision queue for assessment findings — the only path to Approved or Rejected."
 whyItsEmpty="Every finding has been decided, or none has been recorded yet."
 actionLabel="Refresh"
 onAction={() => load()}
 />
 )}

 {visibleQueue !== null && visibleQueue.length === 0 && decided.length > 0 && (
 <p className="text-sm text-text-secondary">Queue clear — every pending finding has been decided in this session.</p>
 )}

 {visibleQueue !== null && visibleQueue.length > 0 && (
 <div className="space-y-4">
 <p className="text-sm text-text-secondary">{visibleQueue.length} finding{visibleQueue.length === 1 ? '' : 's'} awaiting review, oldest first.</p>
 {visibleQueue.map(item => {
 const finding = item.finding;
 const isDraftOpen = draft?.findingId === finding.id;
 const busy = decidingId === finding.id;
 return (
 <article key={finding.id} className="border border-border bg-surface rounded-md p-4 space-y-3">
 <div className="flex flex-wrap items-center gap-x-3 gap-y-1.5 text-xs text-text-secondary">
 <span className="font-semibold text-text-primary text-sm">{item.vendorName}</span>
 <span>Assessment <ReferenceId value={item.assessmentId} label={shortId(item.assessmentId)} /></span>
 <StatusBadge status={item.assessmentStatus} />
 {onOpenAssessment && (
 <button
 type="button"
 onClick={() => onOpenAssessment(item.assessmentId)}
 className="text-info font-semibold hover:underline"
 >
 Open assessment
 </button>
 )}
 </div>

 <div className="flex flex-wrap items-center gap-2">
 <ShieldAlert aria-hidden="true" size={16} strokeWidth={1.5} className="text-text-tertiary" />
 <span className="text-sm font-semibold text-text-primary">{finding.title}</span>
 </div>
 <div className="flex flex-wrap items-center gap-2">
 <FindingBadge className={FINDING_TYPE_BADGE[finding.findingType]}>{finding.findingType}</FindingBadge>
 <FindingBadge className={SEVERITY_BADGE[finding.severity]}>{`${finding.severity} severity`}</FindingBadge>
 <FindingBadge className={FINDING_STATUS_BADGE[finding.status]}>{finding.status}</FindingBadge>
 </div>
 <p className="text-sm text-text-secondary whitespace-pre-wrap">{finding.explanation}</p>
 <FindingCitation finding={finding} />
 {!finding.evidenceRecordId && finding.claimId && (
 <p className="text-xs text-text-tertiary">Claim {shortId(finding.claimId)} · No evidence citation on this finding.</p>
 )}
 <p className="text-xs text-text-tertiary">Recorded {formatInstant(finding.createdAt)}</p>

 {isDraftOpen ? (
 <div className="border-t border-border pt-4 space-y-3">
 <p className="text-sm font-semibold text-text-primary">
 {draft.decision === 'Approved' ? 'Approve this finding' : 'Reject this finding'}
 </p>
 <div>
 <label htmlFor={`reason-${finding.id}`} className="block text-xs font-medium text-text-secondary mb-1.5">
 Reason (optional)
 </label>
 <textarea
 id={`reason-${finding.id}`}
 value={draft.reason}
 onChange={(e) => setDraft({ ...draft, reason: e.target.value })}
 rows={2}
 placeholder="Why is this decision right? Recorded with the decision."
 className="w-full bg-surface border border-border rounded-md px-3 py-2 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:ring-2 focus:ring-info"
 />
 </div>
 {itemErrors.get(finding.id) && (
 <p role="alert" className="text-sm text-risk-critical">{itemErrors.get(finding.id)}</p>
 )}
 <div className="flex flex-wrap gap-2">
 <Button
 variant={draft.decision === 'Approved' ? 'primary' : 'secondary'}
 size="sm"
 disabled={decidingId !== null}
 onClick={() => submitDecision(item)}
 >
 {busy ? 'Recording…' : `Confirm ${draft.decision === 'Approved' ? 'Approval' : 'Rejection'}`}
 </Button>
 <Button variant="secondary" size="sm" disabled={busy} onClick={() => setDraft(null)}>
 Cancel
 </Button>
 </div>
 </div>
 ) : (
 <div className="space-y-2">
 <div className="flex flex-wrap gap-2">
 <Button
 variant="primary"
 size="sm"
 disabled={decidingId !== null}
 onClick={() => setDraft({ findingId: finding.id, decision: 'Approved', reason: '' })}
 >
 <Check aria-hidden="true" size={16} className="mr-1.5" /> Approve
 </Button>
 <Button
 variant="secondary"
 size="sm"
 disabled={decidingId !== null}
 onClick={() => setDraft({ findingId: finding.id, decision: 'Rejected', reason: '' })}
 >
 <X aria-hidden="true" size={16} className="mr-1.5" /> Reject
 </Button>
 </div>
 {itemErrors.get(finding.id) && (
 <p role="alert" className="text-sm text-risk-critical">{itemErrors.get(finding.id)}</p>
 )}
 </div>
 )}
 </article>
 );
 })}
 </div>
 )}

 {decided.length > 0 && (
 <div className="space-y-4">
 <SectionHeading title={`Decided in this session (${decided.length})`} />
 {decided.map(receipt => (
 <article key={receipt.finding.id} className="border border-border bg-surface rounded-md p-4 space-y-2.5">
 <div className="flex flex-wrap items-center gap-x-3 gap-y-1.5 text-xs text-text-secondary">
 <span className="font-semibold text-text-primary text-sm">{receipt.vendorName}</span>
 <span>Assessment <ReferenceId value={receipt.assessmentId} label={shortId(receipt.assessmentId)} /></span>
 </div>
 <div className="flex flex-wrap items-center gap-2">
 <span className="text-sm font-semibold text-text-primary">{receipt.finding.title}</span>
 <FindingBadge className={FINDING_STATUS_BADGE[receipt.finding.status]}>{receipt.finding.status}</FindingBadge>
 </div>
 <p className="text-xs text-text-tertiary">
 Decided by {userLabel(receipt.finding.decidedByUserId)}
 {receipt.finding.decidedAt && <> · {formatInstant(receipt.finding.decidedAt)}</>}
 {receipt.finding.decisionReason && <> · Reason: {receipt.finding.decisionReason}</>}
 </p>
 </article>
 ))}
 </div>
 )}
 </div>
 );
}
