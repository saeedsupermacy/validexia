// src/features/outcomes-review/OutcomesReviewPanel.tsx
import { useCallback, useEffect, useState } from 'react';
import { Button } from '../../shared/ui/core';
import {
 DataTable, DecisionStamp, MetricStrip, ReferenceId, StatusChip,
} from '../../shared/ui/ledger';
import type { TenantContext } from '../../shared/api/session';
import { navigateTo } from '../../shared/navigation';
import {
 ACTION_STATUS_LABELS,
 DECISION_LABELS,
 PLAN_STATUS_LABELS,
 formatDate,
 formatInstant,
 userLabel,
} from '../remediation/service';
import {
 CADENCE_LABELS,
 EVENT_STATUS_LABELS,
 RECORD_STATUS_LABELS,
 REVIEW_OUTCOME_LABELS,
} from '../monitoring/service';
import { ACTION_LABELS, HISTORY_EVENT_LABELS } from '../scenario-execution/service';
import { OutcomeAssessmentsPanel } from '../outcome-assessments/OutcomeAssessmentsPanel';
import {
 CONCLUSION_LABELS as ASSESSMENT_CONCLUSION_LABELS,
 FOLLOW_UP_TRIGGER_LABELS as ASSESSMENT_TRIGGER_LABELS,
 LIMITATION_LABELS as ASSESSMENT_LIMITATION_LABELS,
 OBSERVED_LABELS as ASSESSMENT_OBSERVED_LABELS,
 STATUS_LABELS as ASSESSMENT_STATUS_LABELS,
} from '../outcome-assessments/service';
import type {
 ApiInstructionReview,
 ApiOutcomeReview,
 ApiReviewCapability,
} from './api';
import {
 CLASSIFICATION_LABELS,
 EFFECTIVENESS_LABELS,
 OUTSTANDING_LABELS,
 REVIEW_NOTICE,
 apiErrorMessage,
 loadCapabilities,
 loadReview,
} from './service';

/**
 * Execution outcomes and effectiveness review (M3.20), shown inside the
 * package detail below the execution panel. Strictly read-only: this panel
 * has no execute, authorize, change, close, accept, decide, upload, or unlink
 * controls — it only reconciles actual server records and navigates to the
 * existing workflows where those actions belong. Limitations, coverage gaps,
 * and unknown items are visible text, never tooltips. No mock data.
 */

function classificationChip(instruction: ApiInstructionReview) {
 switch (instruction.classification) {
 case 'SUCCEEDED':
 return <StatusChip tone="low" label={CLASSIFICATION_LABELS[instruction.classification]} />;
 case 'FAILED':
 return <StatusChip tone="critical" label={CLASSIFICATION_LABELS[instruction.classification]} />;
 case 'BLOCKED':
 case 'AUTHORIZED_NOT_EXECUTED':
 return <StatusChip tone="moderate" label={CLASSIFICATION_LABELS[instruction.classification]} />;
 case 'CANCELLED':
 return <StatusChip tone="neutral" label={CLASSIFICATION_LABELS[instruction.classification]} />;
 default:
 return <StatusChip tone="info" label={CLASSIFICATION_LABELS[instruction.classification]} />;
 }
}

function assessmentMark(status: string, label: string) {
 if (status === 'APPROVED') return <DecisionStamp tone="approved" label={label} />;
 if (status === 'REJECTED') return <DecisionStamp tone="rejected" label={label} />;
 return <StatusChip tone="moderate" label={label} />;
}

function parameterText(instruction: ApiInstructionReview, tenant: TenantContext | null): string {
 const params = instruction.parameterSummary;
 const parts: string[] = [];
 if (params.title) parts.push(`title “${params.title}”`);
 if (params.ownerUserId) parts.push(`owner ${userLabel(params.ownerUserId, tenant)}`);
 if (params.newOwnerUserId) {
 parts.push(
 `owner ${userLabel(params.expectedCurrentOwnerUserId ?? null, tenant)} → ${userLabel(params.newOwnerUserId, tenant)}`,
 );
 }
 if (params.newCadence) {
 parts.push(`cadence ${params.expectedCurrentCadence ?? '?'} → ${params.newCadence}`);
 }
 if (params.outcome) parts.push(`review outcome ${params.outcome}`);
 if (params.dueDate) parts.push(`due ${params.dueDate}`);
 if (instruction.redactedParameterKeys.length > 0) {
 parts.push(`redacted: ${instruction.redactedParameterKeys.join(', ')}`);
 }
 return parts.join(' · ') || 'No parameters recorded.';
}

export function OutcomesReviewPanel({
 packageId,
 tenant,
}: {
 packageId: string;
 tenant: TenantContext | null;
}) {
 const [review, setReview] = useState<ApiOutcomeReview | null>(null);
 const [capabilities, setCapabilities] = useState<ApiReviewCapability[]>([]);
 const [error, setError] = useState<string | null>(null);
 const [loading, setLoading] = useState(true);

 const load = useCallback(async () => {
 setLoading(true);
 try {
 const [loaded, caps] = await Promise.all([
 loadReview(packageId),
 loadCapabilities().catch(() => [] as ApiReviewCapability[]),
 ]);
 setReview(loaded);
 setCapabilities(caps);
 setError(null);
 } catch (loadError) {
 setError(apiErrorMessage(loadError));
 setReview(null);
 } finally {
 setLoading(false);
 }
 }, [packageId]);

 useEffect(() => {
 let cancelled = false;
 loadReview(packageId)
 .then(loaded => {
 if (!cancelled) {
 setReview(loaded);
 setError(null);
 setLoading(false);
 }
 })
 .catch((loadError: unknown) => {
 if (!cancelled) {
 setError(apiErrorMessage(loadError));
 setLoading(false);
 }
 });
 loadCapabilities()
 .then(caps => { if (!cancelled) setCapabilities(caps); })
 .catch(() => { if (!cancelled) setCapabilities([]); });
 return () => { cancelled = true; };
 }, [packageId]);

 const context = review?.decisionContext;
 const summary = review?.executionSummary;
 const effectiveness = review?.effectiveness;

 return (
 <div className="mt-8">
 <div className="flex flex-wrap items-center justify-between gap-3">
 <h3 className="text-sm font-semibold text-text-primary m-0">
 Execution outcomes &amp; effectiveness review
 </h3>
 <Button type="button" variant="outline" size="sm" disabled={loading} onClick={() => void load()}>
 Refresh review
 </Button>
 </div>
 <p className="text-sm text-text-secondary mt-1">{REVIEW_NOTICE}</p>
 {loading && <p className="text-sm text-text-secondary mt-2">Loading outcome review…</p>}
 {error && <p className="text-sm text-risk-critical mt-2">{error}</p>}

 {review && context && summary && effectiveness && (
 <div className="space-y-6 mt-4">
 <section aria-label="Overview" className="border border-border bg-surface rounded-md p-4">
 <h4 className="text-sm font-semibold text-text-primary m-0">Overview</h4>
 <p className="text-sm text-text-secondary mt-2 mb-0">
 Package status <span className="font-semibold text-text-primary">{context.packageStatus}</span>
 {context.approvedSubmissionVersion !== null ? (
 <>
 {' '}· approved submission <span className="font-semibold text-text-primary">#{context.approvedSubmissionVersion}</span>
 {' '}by {userLabel(context.approvedByUserId, tenant)} at {formatInstant(context.approvedAt)}
 {context.approvalReason ? <> — “{context.approvalReason}”</> : null}
 </>
 ) : (
 <> · no approval decision, so no execution plan can exist</>
 )}
 {' '}· {summary.planCount} execution plan(s), {summary.instructionTotal} instruction(s).
 </p>
 <div className="mt-3">
 <MetricStrip
 ariaLabel="Instruction outcome counts"
 items={[
 { label: 'Succeeded', value: summary.succeeded, detail: `of ${summary.instructionTotal} instructions` },
 { label: 'Failed', value: summary.failed, detail: `of ${summary.instructionTotal} instructions`, tone: summary.failed > 0 ? 'critical' as const : 'default' as const },
 { label: 'Blocked', value: summary.blocked, detail: `of ${summary.instructionTotal} instructions`, tone: summary.blocked > 0 ? 'warning' as const : 'default' as const },
 { label: 'Cancelled', value: summary.cancelled, detail: `of ${summary.instructionTotal} instructions` },
 { label: 'Authorized not executed', value: summary.authorizedNotExecuted, detail: `of ${summary.instructionTotal} instructions` },
 { label: 'Executing', value: summary.executing, detail: `of ${summary.instructionTotal} instructions` },
 { label: 'Unknown', value: summary.unknown, detail: `of ${summary.instructionTotal} instructions` },
 ]}
 />
 </div>
 {context.versions.length > 1 && (
 <p className="text-xs text-text-secondary mt-2 mb-0">
 Submission versions: {context.versions.map(version =>
 `#${version.submissionVersion}${version.approvedVersion ? ' (approved)' : ''}`).join(', ')}.
 Newer versions never replace the approved version this review is bound to.
 </p>
 )}
 {summary.plans.map(plan => (
 <p key={plan.id} className="text-xs text-text-secondary mt-2 mb-0">
 Plan <ReferenceId value={plan.id} label={`${plan.id.slice(0, 8)}…`} /> is <span className="font-semibold text-text-primary">{plan.status}</span>, bound to approved
 submission #{plan.approvedSubmissionVersion} · {plan.instructionSucceeded}/
 {plan.instructionTotal} instructions succeeded.
 </p>
 ))}
 <p className="text-xs text-text-secondary mt-2 mb-0">
 Evidence: {review.evidence.filter(item => item.active).length} active link(s) across the
 package and linked records. Outstanding items: {review.outstanding.length}.
 Review generated {formatInstant(review.generatedAt)} from current records; nothing was
 changed by generating it.
 </p>
 </section>

 <section aria-label="What changed, what is unknown, and causality" className="border border-border bg-surface rounded-md p-4">
 <h4 className="text-sm font-semibold text-text-primary m-0">
 What changed, what is unknown, and causality
 </h4>
 <p className="text-sm text-text-secondary mt-2 mb-0 flex flex-wrap items-center gap-2">
 <span>Effectiveness:</span>
 <StatusChip
 tone={effectiveness.classification === 'DOCUMENTED_POSITIVE_CHANGE' ? 'low'
 : effectiveness.classification === 'NEGATIVE_CHANGE' ? 'critical'
 : effectiveness.classification === 'NO_CHANGE' ? 'moderate' : 'neutral'}
 label={EFFECTIVENESS_LABELS[effectiveness.classification]}
 />
 <span>Causal attribution:</span>
 <DecisionStamp tone="neutral" label={effectiveness.causalAttribution.split('_').join(' ')} />
 </p>
 <p className="text-sm text-text-secondary mt-2 mb-0">{effectiveness.basis}</p>
 <p className="text-sm text-text-secondary mt-2 mb-0">{effectiveness.causalBasis}</p>
 {effectiveness.whatChanged.length > 0 && (
 <>
 <p className="text-xs font-semibold text-text-primary mt-3 mb-1">What changed (recorded facts)</p>
 <ul className="text-sm text-text-secondary mt-0 mb-0 pl-5">
 {effectiveness.whatChanged.map((item, index) => <li key={index}>{item}</li>)}
 </ul>
 </>
 )}
 <p className="text-xs font-semibold text-text-primary mt-3 mb-1">What remains unknown</p>
 <ul className="text-sm text-text-secondary mt-0 mb-0 pl-5">
 {effectiveness.unknown.map((item, index) => <li key={index}>{item}</li>)}
 </ul>
 </section>

 <div>
 <h4 className="text-sm font-semibold text-text-primary m-0">Instruction reconciliation</h4>
 {review.instructions.length === 0 && (
 <p className="text-sm text-text-secondary mt-1 mb-0">
 No instructions exist yet. Approval alone executed nothing.
 </p>
 )}
 {review.instructions.length > 0 && (
 <div className="mt-2">
 <DataTable
 caption="Instruction reconciliation"
 columns={[
 {
 key: 'instruction',
 header: 'Instruction',
 render: (instruction) => (
 <span>
 <span className="block font-medium text-text-primary">
 {ACTION_LABELS[instruction.actionType] ?? instruction.actionType}
 </span>
 <span className="block text-xs text-text-secondary">
 Target {instruction.targetType}{' '}
 <ReferenceId value={instruction.targetId} label={`${instruction.targetId.slice(0, 8)}…`} />
 {' '}· {parameterText(instruction, tenant)}
 </span>
 <span className="block text-xs text-text-secondary">{instruction.classificationNote}</span>
 </span>
 ),
 },
 {
 key: 'outcome',
 header: 'Outcome',
 render: (instruction) => (
 <span>
 {classificationChip(instruction)}
 <span className="block text-xs text-text-secondary mt-1">
 Actual state {instruction.actualStatus} · attempts {instruction.attemptCount}
 {instruction.failureCode ? ` · ${instruction.failureCode}` : ''}
 </span>
 {instruction.failureDescription && (
 <span className="block text-xs text-text-secondary">{instruction.failureDescription}</span>
 )}
 </span>
 ),
 },
 {
 key: 'authorization',
 header: 'Authorization / execution',
 render: (instruction) => (
 <span className="text-xs text-text-secondary">
 <span className="block">
 Proposed by {userLabel(instruction.createdByUserId, tenant)} at{' '}
 {formatInstant(instruction.createdAt)}
 </span>
 <span className="block">
 {instruction.authorizedByUserId
 ? `Authorized by ${userLabel(instruction.authorizedByUserId, tenant)} at ${formatInstant(instruction.authorizedAt)}`
 : 'Not authorized'}
 </span>
 <span className="block">
 {instruction.executedByUserId
 ? `Executed by ${userLabel(instruction.executedByUserId, tenant)} at ${formatInstant(instruction.executedAt)}`
 : 'Not executed'}
 </span>
 {instruction.history.length > 0 && (
 <span className="block">
 History: {instruction.history.map(event =>
 HISTORY_EVENT_LABELS[event.eventType] ?? event.eventType).join(' → ')}
 </span>
 )}
 </span>
 ),
 },
 {
 key: 'result',
 header: 'Result',
 render: (instruction) => (
 <span className="text-xs text-text-secondary">
 {instruction.resultId ? (
 <>
 {instruction.resultType}{' '}
 <ReferenceId value={instruction.resultId} label={`${instruction.resultId.slice(0, 8)}…`} />{' '}
 {instruction.resultVerifiable ? '(verified)' : '(unverifiable in this tenant)'}
 </>
 ) : 'No result recorded'}
 {instruction.cancelReason && <span className="block">Cancelled: {instruction.cancelReason}</span>}
 </span>
 ),
 },
 ]}
 rows={review.instructions}
 rowKey={(instruction) => instruction.id}
 />
 </div>
 )}
 </div>

 <div>
 <div className="flex flex-wrap items-center justify-between gap-3">
 <h4 className="text-sm font-semibold text-text-primary m-0">Remediation follow-through</h4>
 <Button type="button" variant="outline" size="sm" onClick={() => navigateTo('remediation')}>
 Open remediation workspace
 </Button>
 </div>
 {review.remediation.length === 0 && (
 <p className="text-sm text-text-secondary mt-1 mb-0">
 No remediation plan is explicitly linked by an instruction target or result.
 </p>
 )}
 {review.remediation.map(plan => (
 <div key={plan.planId} className="border border-border bg-surface rounded-md p-4 mt-3">
 <p className="text-sm m-0">
 <span className="font-semibold text-text-primary">{plan.title}</span>{' '}
 <StatusChip
 tone={plan.closedByDecision ? 'low' : plan.riskAcceptedByDecision ? 'moderate' : 'info'}
 label={PLAN_STATUS_LABELS[plan.status] ?? plan.status}
 />
 {plan.overdue && <> <StatusChip tone="critical" label="Overdue" /></>}
 </p>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Finding “{plan.findingTitle}” ({plan.severity}, finding status {plan.findingStatus}) ·
 owner {userLabel(plan.ownerUserId, tenant)} · due {formatDate(plan.dueDate)} · cycle{' '}
 {plan.cycle} · linked by {plan.linkage}
 {plan.planCreatedByInstruction ? ' · plan created by instruction' : ''} · evidence links:{' '}
 {plan.evidenceCount}
 </p>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Separate facts: plan created {formatInstant(plan.createdAt)} · actions {plan.actionCompleted}/
 {plan.actionTotal} completed · finding closed by decision:{' '}
 {plan.closedByDecision ? 'yes' : 'no'} · risk accepted by decision:{' '}
 {plan.riskAcceptedByDecision ? 'yes' : 'no'}. Completed actions never auto-close a plan.
 </p>
 {plan.actions.map(action => (
 <p key={action.id} className="text-xs text-text-secondary mt-1 mb-0">
 Action “{action.title}” — {ACTION_STATUS_LABELS[action.status] ?? action.status}
 {action.overdue ? ' (overdue)' : ''} · owner {userLabel(action.ownerUserId, tenant)} ·
 due {formatDate(action.dueDate)}
 {action.createdByInstruction ? ' · created by instruction' : ''}
 </p>
 ))}
 {plan.decisions.map(decision => (
 <p key={decision.id} className="text-xs text-text-secondary mt-1 mb-0">
 Decision {DECISION_LABELS[decision.decisionType] ?? decision.decisionType} by{' '}
 {userLabel(decision.decidedByUserId, tenant)} at {formatInstant(decision.decidedAt)} on
 submission #{decision.submissionVersion}: {decision.reason}
 </p>
 ))}
 </div>
 ))}
 </div>

 <div>
 <div className="flex flex-wrap items-center justify-between gap-3">
 <h4 className="text-sm font-semibold text-text-primary m-0">Monitoring follow-through</h4>
 <div className="flex gap-2">
 <Button type="button" variant="outline" size="sm" onClick={() => navigateTo('monitoring')}>
 Open monitoring workspace
 </Button>
 <Button type="button" variant="outline" size="sm" onClick={() => navigateTo('risk-events')}>
 Open risk events
 </Button>
 </div>
 </div>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Monitoring here is manual/internal record-keeping inside Validexia. No external or
 continuous monitoring is enabled or claimed; manual observations are user-reported.
 </p>
 {review.monitoring.length === 0 && (
 <p className="text-sm text-text-secondary mt-1 mb-0">
 No monitoring record is explicitly linked by an instruction target or result.
 </p>
 )}
 {review.monitoring.map(record => (
 <div key={record.recordId} className="border border-border bg-surface rounded-md p-4 mt-3">
 <p className="text-sm m-0">
 <span className="font-semibold text-text-primary">{record.targetLabel ?? record.targetType}</span>{' '}
 <StatusChip
 tone={record.status === 'ACTIVE' ? 'info' : 'moderate'}
 label={RECORD_STATUS_LABELS[record.status] ?? record.status}
 />
 {record.overdue && <> <StatusChip tone="critical" label="Review overdue" /></>}
 </p>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 {record.monitoringKind.split('_').join(' ')} · cadence{' '}
 {CADENCE_LABELS[record.cadence] ?? record.cadence} · owner{' '}
 {userLabel(record.ownerUserId, tenant)} · last reviewed {formatDate(record.lastReviewedAt)} ·
 next review {formatDate(record.nextReviewAt)} · linked by {record.linkage} · evidence
 links: {record.evidenceCount}
 </p>
 {record.reviews.length === 0 && (
 <p className="text-xs text-text-secondary mt-1 mb-0">No manual review recorded yet.</p>
 )}
 {record.reviews.map(monitoringReview => (
 <p key={monitoringReview.id} className="text-xs text-text-secondary mt-1 mb-0">
 Review {REVIEW_OUTCOME_LABELS[monitoringReview.outcome] ?? monitoringReview.outcome} by{' '}
 {userLabel(monitoringReview.reviewedByUserId, tenant)} at{' '}
 {formatInstant(monitoringReview.reviewedAt)}
 {monitoringReview.recordedByInstruction ? ' · recorded by instruction' : ''}
 {monitoringReview.notes ? ` — ${monitoringReview.notes}` : ''}
 </p>
 ))}
 {record.linkedEvents.map(event => (
 <p key={event.id} className="text-xs text-text-secondary mt-1 mb-0">
 Risk event “{event.title}” — {EVENT_STATUS_LABELS[event.status] ?? event.status} ·{' '}
 {event.sourceType === 'MANUAL_OBSERVATION'
 ? `user-reported by ${userLabel(event.reporterUserId, tenant)}`
 : 'generated inside Validexia'}{' '}
 · severity {event.severity} · linked by {event.linkage}
 {event.unresolved ? ' · unresolved' : ''}
 </p>
 ))}
 </div>
 ))}
 </div>

 <div>
 <div className="flex flex-wrap items-center justify-between gap-3">
 <h4 className="text-sm font-semibold text-text-primary m-0">Evidence</h4>
 <Button type="button" variant="outline" size="sm" onClick={() => navigateTo('documents')}>
 Open documents workspace
 </Button>
 </div>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 A linked document is supporting material, never proof an outcome occurred. Metadata only —
 no copies are shown here.
 </p>
 {review.evidence.length === 0 && (
 <p className="text-sm text-text-secondary mt-1 mb-0">
 No evidence document is linked to the package or its linked records.
 </p>
 )}
 {review.evidence.map((item, index) => (
 <p key={`${item.targetType}-${item.targetId}-${item.documentId}-${index}`}
 className="text-xs text-text-secondary mt-1 mb-0">
 {item.fileName} ({item.fileType}, {item.fileSize} bytes) → {item.targetType}{' '}
 <ReferenceId value={item.targetId} label={`${item.targetId.slice(0, 8)}…`} />
 {' '}· {item.active ? 'active link' : 'unlinked (history retained)'} ·{' '}
 {item.available ? 'available' : `not available (${item.processingStatus})`}
 {item.sha256
 ? <> · SHA-256 <span className="font-mono">{item.sha256.slice(0, 16)}…</span></>
 : ' · SHA-256 unavailable'}
 </p>
 ))}
 </div>

 <div>
 <h4 className="text-sm font-semibold text-text-primary m-0">
 Human effectiveness assessments (separate from derived outcomes)
 </h4>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 A human assessor's structured observation and proposed conclusion, independently
 reviewed. An approved conclusion is a human conclusion, not an execution result; it
 changes no operational record and causal attribution remains NOT ESTABLISHED.
 </p>
 {review.assessments.length === 0 && (
 <p className="text-sm text-text-secondary mt-1 mb-0">
 No outcome assessment exists for this package yet.
 </p>
 )}
 {review.assessments.length > 0 && (
 <p className="text-xs text-text-secondary mt-1 mb-0">
 {review.assessmentLineage.note}
 {review.assessmentLineage.latestApprovedAssessmentId
 ? ` Latest approved: ${review.assessmentLineage.latestApprovedAssessmentId.slice(0, 8)}….`
 : ' No approved conclusion yet.'}
 {review.assessmentLineage.previousApprovedAssessmentId
 ? ` Previous approved: ${review.assessmentLineage.previousApprovedAssessmentId.slice(0, 8)}….`
 : ''}
 {review.assessmentLineage.latestSubmittedAssessmentId
 ? ` Latest submitted: ${review.assessmentLineage.latestSubmittedAssessmentId.slice(0, 8)}….`
 : ''}
 {review.assessmentLineage.pendingAssessmentIds.length > 0
 ? ` Pending review: ${review.assessmentLineage.pendingAssessmentIds.map(id => `${id.slice(0, 8)}…`).join(', ')} (pending is never an approved conclusion).`
 : ''}
 </p>
 )}
 {review.assessments.map(item => (
 <div key={item.id} className="border border-border bg-surface rounded-md p-4 mt-3">
 <p className="text-sm m-0">
 {assessmentMark(item.status, ASSESSMENT_STATUS_LABELS[item.status] ?? item.status)}{' '}
 {item.approvedConclusion
 ? <>Approved conclusion <span className="font-semibold text-text-primary">{ASSESSMENT_CONCLUSION_LABELS[item.approvedConclusion] ?? item.approvedConclusion}</span> by {userLabel(item.reviewerUserId, tenant)} at {formatInstant(item.reviewedAt)}</>
 : <>Proposed conclusion <span className="font-semibold text-text-primary">{item.proposedConclusion ? ASSESSMENT_CONCLUSION_LABELS[item.proposedConclusion] ?? item.proposedConclusion : 'not recorded'}</span> (not approved)</>}
 </p>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Scope {item.scopeType} · approved submission #{item.approvedSubmissionVersion}
 {' '}· assessment submission #{item.submissionVersion} · assessor {userLabel(item.assessorUserId, tenant)}
 {item.submittedByUserId ? ` · submitted by ${userLabel(item.submittedByUserId, tenant)} at ${formatInstant(item.submittedAt)}` : ''}
 {' '}· observed {item.observedClassification ? ASSESSMENT_OBSERVED_LABELS[item.observedClassification] ?? item.observedClassification : 'not recorded'}
 {' '}· evidence documents {item.evidenceCount} · causal attribution NOT ESTABLISHED
 </p>
 {item.parentAssessmentId && (
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Follow-up of assessment <ReferenceId value={item.parentAssessmentId} label={`${item.parentAssessmentId.slice(0, 8)}…`} /> submission
 #{item.parentSubmissionVersion} · trigger{' '}
 {item.followUpTrigger
 ? ASSESSMENT_TRIGGER_LABELS[item.followUpTrigger] ?? item.followUpTrigger
 : 'not recorded'}
 {item.followUpReason ? ` — ${item.followUpReason}` : ''}
 {item.evidenceAddedCount !== null
 ? ` · evidence documents added vs parent: ${item.evidenceAddedCount}`
 : ' · evidence additions unavailable in this bounded read'}
 {review.assessmentLineage.pendingAssessmentIds.includes(item.id)
 ? ' · pending — the latest approved conclusion above still stands'
 : ''}
 {review.assessmentLineage.latestApprovedAssessmentId === item.id
 ? ' · latest approved conclusion' : ''}
 {review.assessmentLineage.previousApprovedAssessmentId === item.id
 ? ' · previous approved conclusion (preserved, not invalidated)' : ''}
 </p>
 )}
 {item.limitations.length > 0 && (
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Limitations: {item.limitations.map(code => ASSESSMENT_LIMITATION_LABELS[code] ?? code).join(', ')}
 {item.limitationNote ? ` — ${item.limitationNote}` : ''}
 </p>
 )}
 </div>
 ))}
 </div>

 <div>
 <h4 className="text-sm font-semibold text-text-primary m-0">Outstanding &amp; unknown</h4>
 {review.outstanding.length === 0 && (
 <p className="text-sm text-text-secondary mt-1 mb-0">Nothing outstanding is recorded.</p>
 )}
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {review.outstanding.map((item, index) => (
 <li key={index}>
 <span className="font-semibold text-text-primary">{OUTSTANDING_LABELS[item.type] ?? item.type}:</span> {item.description}
 {' '}(source {item.sourceType}{' '}
 <ReferenceId value={item.sourceId} label={`${item.sourceId.slice(0, 8)}…`} />)
 </li>
 ))}
 </ul>
 </div>

 <div>
 <h4 className="text-sm font-semibold text-text-primary m-0">Coverage &amp; limitations</h4>
 <div className="mt-2">
 <DataTable
 caption="Review coverage by section"
 columns={[
 { key: 'section', header: 'Section', render: (section) => section.section },
 { key: 'returned', header: 'Returned', numeric: true, render: (section) => <span className="font-mono">{section.returned}</span> },
 { key: 'total', header: 'Total', numeric: true, render: (section) => <span className="font-mono">{section.total ?? '—'}</span> },
 {
 key: 'note',
 header: 'Note',
 render: (section) => (
 <span>
 {section.incomplete ? '(incomplete — bounded read) ' : ''}{section.note}
 </span>
 ),
 },
 ]}
 rows={review.coverage.sections}
 rowKey={(section) => section.section}
 emptyMessage="No coverage sections recorded."
 />
 </div>
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {review.coverage.unavailable.map((item, index) => (
 <li key={`unavailable-${index}`}>Unavailable: {item}</li>
 ))}
 {review.limitations.map((item, index) => (
 <li key={`limitation-${index}`}>{item}</li>
 ))}
 </ul>
 {capabilities.length > 0 && (
 <>
 <p className="text-xs font-semibold text-text-primary mt-3 mb-1">Capability matrix</p>
 <DataTable
 caption="Outcome review capability matrix"
 columns={[
 { key: 'area', header: 'Area', render: (capability) => <span className="font-medium text-text-primary">{capability.area}</span> },
 { key: 'status', header: 'Status', render: (capability) => <StatusChip tone="neutral" label={capability.status} /> },
 { key: 'establishable', header: 'Establishable', render: (capability) => capability.establishable },
 { key: 'limitations', header: 'Limitations', render: (capability) => capability.limitations },
 ]}
 rows={capabilities}
 rowKey={(capability) => capability.area}
 />
 </>
 )}
 </div>

 <OutcomeAssessmentsPanel
 packageId={packageId}
 tenant={tenant}
 scopeOptions={{
 plans: summary.plans.map(plan => ({
 id: plan.id, status: plan.status,
 approvedSubmissionVersion: plan.approvedSubmissionVersion,
 })),
 instructions: review.instructions.map(instruction => ({
 id: instruction.id, planId: instruction.planId,
 label: ACTION_LABELS[instruction.actionType] ?? instruction.actionType,
 status: instruction.actualStatus,
 })),
 remediation: review.remediation.map(plan => ({
 planId: plan.planId, title: plan.title, status: plan.status,
 })),
 monitoring: review.monitoring.map(record => ({
 recordId: record.recordId,
 label: record.targetLabel ?? record.targetType,
 status: record.status,
 })),
 }}
 />
 </div>
 )}
 </div>
 );
}
