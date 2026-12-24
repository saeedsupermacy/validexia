// src/features/outcomes-review/OutcomesReviewPanel.tsx
import { useCallback, useEffect, useState } from 'react';
import { Button, Card, StatusBadge } from '../../shared/ui/core';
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

function classificationBadge(instruction: ApiInstructionReview) {
 switch (instruction.classification) {
 case 'SUCCEEDED':
 return <StatusBadge status="success" label={CLASSIFICATION_LABELS[instruction.classification]} />;
 case 'FAILED':
 return <StatusBadge status="critical" label={CLASSIFICATION_LABELS[instruction.classification]} />;
 case 'BLOCKED':
 case 'AUTHORIZED_NOT_EXECUTED':
 return <StatusBadge status="warning" label={CLASSIFICATION_LABELS[instruction.classification]} />;
 case 'CANCELLED':
 return <StatusBadge status="critical" label={CLASSIFICATION_LABELS[instruction.classification]} />;
 default:
 return <StatusBadge status="info" label={CLASSIFICATION_LABELS[instruction.classification]} />;
 }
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
 <Card>
 <div className="p-4">
 <h4 className="text-sm font-semibold text-text-primary m-0">Overview</h4>
 <p className="text-sm text-text-secondary mt-2 mb-0">
 Package status <strong>{context.packageStatus}</strong>
 {context.approvedSubmissionVersion !== null ? (
 <>
 {' '}· approved submission <strong>#{context.approvedSubmissionVersion}</strong>
 {' '}by {userLabel(context.approvedByUserId, tenant)} at {formatInstant(context.approvedAt)}
 {context.approvalReason ? <> — “{context.approvalReason}”</> : null}
 </>
 ) : (
 <> · no approval decision, so no execution plan can exist</>
 )}
 {' '}· {summary.planCount} execution plan(s), {summary.instructionTotal} instruction(s):
 {' '}{summary.succeeded} succeeded, {summary.failed} failed, {summary.blocked} blocked,
 {' '}{summary.cancelled} cancelled, {summary.authorizedNotExecuted} authorized not executed,
 {' '}{summary.executing} executing, {summary.unknown} unknown.
 </p>
 {context.versions.length > 1 && (
 <p className="text-xs text-text-secondary mt-2 mb-0">
 Submission versions: {context.versions.map(version =>
 `#${version.submissionVersion}${version.approvedVersion ? ' (approved)' : ''}`).join(', ')}.
 Newer versions never replace the approved version this review is bound to.
 </p>
 )}
 {summary.plans.map(plan => (
 <p key={plan.id} className="text-xs text-text-secondary mt-2 mb-0">
 Plan {plan.id.slice(0, 8)}… is <strong>{plan.status}</strong>, bound to approved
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
 </div>
 </Card>

 <Card>
 <div className="p-4">
 <h4 className="text-sm font-semibold text-text-primary m-0">
 What changed, what is unknown, and causality
 </h4>
 <p className="text-sm text-text-secondary mt-2 mb-0">
 Effectiveness:{' '}
 <StatusBadge
 status={effectiveness.classification === 'DOCUMENTED_POSITIVE_CHANGE' ? 'success' : 'warning'}
 label={EFFECTIVENESS_LABELS[effectiveness.classification]}
 />
 {' '}Causal attribution: <strong>{effectiveness.causalAttribution.split('_').join(' ')}</strong>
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
 </div>
 </Card>

 <div>
 <h4 className="text-sm font-semibold text-text-primary m-0">Instruction reconciliation</h4>
 {review.instructions.length === 0 && (
 <p className="text-sm text-text-secondary mt-1 mb-0">
 No instructions exist yet. Approval alone executed nothing.
 </p>
 )}
 {review.instructions.length > 0 && (
 <div className="overflow-x-auto mt-2">
 <table className="w-full text-sm">
 <thead>
 <tr className="text-left text-xs text-text-secondary border-b border-border">
 <th className="py-2 pr-3">Instruction</th>
 <th className="py-2 pr-3">Outcome</th>
 <th className="py-2 pr-3">Authorization / execution</th>
 <th className="py-2">Result</th>
 </tr>
 </thead>
 <tbody>
 {review.instructions.map(instruction => (
 <tr key={instruction.id} className="border-b border-border/60 align-top">
 <td className="py-3 pr-3">
 <p className="font-medium text-text-primary m-0">
 {ACTION_LABELS[instruction.actionType] ?? instruction.actionType}
 </p>
 <p className="text-xs text-text-secondary m-0">
 Target {instruction.targetType} {instruction.targetId.slice(0, 8)}… ·{' '}
 {parameterText(instruction, tenant)}
 </p>
 <p className="text-xs text-text-secondary m-0">{instruction.classificationNote}</p>
 </td>
 <td className="py-3 pr-3">
 {classificationBadge(instruction)}
 <p className="text-xs text-text-secondary mt-1 mb-0">
 Actual state {instruction.actualStatus} · attempts {instruction.attemptCount}
 {instruction.failureCode ? ` · ${instruction.failureCode}` : ''}
 </p>
 {instruction.failureDescription && (
 <p className="text-xs text-text-secondary m-0">{instruction.failureDescription}</p>
 )}
 </td>
 <td className="py-3 pr-3 text-xs text-text-secondary">
 <p className="m-0">
 Proposed by {userLabel(instruction.createdByUserId, tenant)} at{' '}
 {formatInstant(instruction.createdAt)}
 </p>
 <p className="m-0">
 {instruction.authorizedByUserId
 ? `Authorized by ${userLabel(instruction.authorizedByUserId, tenant)} at ${formatInstant(instruction.authorizedAt)}`
 : 'Not authorized'}
 </p>
 <p className="m-0">
 {instruction.executedByUserId
 ? `Executed by ${userLabel(instruction.executedByUserId, tenant)} at ${formatInstant(instruction.executedAt)}`
 : 'Not executed'}
 </p>
 {instruction.history.length > 0 && (
 <p className="m-0">
 History: {instruction.history.map(event =>
 HISTORY_EVENT_LABELS[event.eventType] ?? event.eventType).join(' → ')}
 </p>
 )}
 </td>
 <td className="py-3 text-xs text-text-secondary">
 {instruction.resultId ? (
 <>
 {instruction.resultType} {instruction.resultId.slice(0, 8)}…{' '}
 {instruction.resultVerifiable ? '(verified)' : '(unverifiable in this tenant)'}
 </>
 ) : 'No result recorded'}
 {instruction.cancelReason && <p className="m-0">Cancelled: {instruction.cancelReason}</p>}
 </td>
 </tr>
 ))}
 </tbody>
 </table>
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
 <Card key={plan.planId}>
 <div className="p-4">
 <p className="text-sm m-0">
 <strong>{plan.title}</strong>{' '}
 <StatusBadge
 status={plan.closedByDecision ? 'success' : plan.riskAcceptedByDecision ? 'warning' : 'info'}
 label={PLAN_STATUS_LABELS[plan.status] ?? plan.status}
 />
 {plan.overdue && <> <StatusBadge status="critical" label="Overdue" /></>}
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
 </Card>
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
 <Card key={record.recordId}>
 <div className="p-4">
 <p className="text-sm m-0">
 <strong>{record.targetLabel ?? record.targetType}</strong>{' '}
 <StatusBadge
 status={record.status === 'ACTIVE' ? 'info' : 'warning'}
 label={RECORD_STATUS_LABELS[record.status] ?? record.status}
 />
 {record.overdue && <> <StatusBadge status="critical" label="Review overdue" /></>}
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
 </Card>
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
 {item.targetId.slice(0, 8)}… · {item.active ? 'active link' : 'unlinked (history retained)'} ·{' '}
 {item.available ? 'available' : `not available (${item.processingStatus})`}
 {item.sha256 ? ` · SHA-256 ${item.sha256.slice(0, 16)}…` : ' · SHA-256 unavailable'}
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
 <Card key={item.id}>
 <div className="p-4">
 <p className="text-sm m-0">
 <StatusBadge
 status={item.status === 'APPROVED' ? 'success' : item.status === 'REJECTED' ? 'critical' : 'warning'}
 label={ASSESSMENT_STATUS_LABELS[item.status] ?? item.status}
 />{' '}
 {item.approvedConclusion
 ? <>Approved conclusion <strong>{ASSESSMENT_CONCLUSION_LABELS[item.approvedConclusion] ?? item.approvedConclusion}</strong> by {userLabel(item.reviewerUserId, tenant)} at {formatInstant(item.reviewedAt)}</>
 : <>Proposed conclusion <strong>{item.proposedConclusion ? ASSESSMENT_CONCLUSION_LABELS[item.proposedConclusion] ?? item.proposedConclusion : 'not recorded'}</strong> (not approved)</>}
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
 Follow-up of assessment {item.parentAssessmentId.slice(0, 8)}… submission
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
 </Card>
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
 <strong>{OUTSTANDING_LABELS[item.type] ?? item.type}:</strong> {item.description}
 {' '}(source {item.sourceType} {item.sourceId.slice(0, 8)}…)
 </li>
 ))}
 </ul>
 </div>

 <div>
 <h4 className="text-sm font-semibold text-text-primary m-0">Coverage &amp; limitations</h4>
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {review.coverage.sections.map(section => (
 <li key={section.section}>
 {section.section}: {section.returned}
 {section.total !== null ? ` of ${section.total}` : ''}
 {section.incomplete ? ' (incomplete — bounded read)' : ''}. {section.note}
 </li>
 ))}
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
 <ul className="text-sm text-text-secondary mt-0 mb-0 pl-5">
 {capabilities.map(capability => (
 <li key={capability.area}>
 <strong>{capability.area}</strong> [{capability.status}] — {capability.establishable}{' '}
 Limitations: {capability.limitations}
 </li>
 ))}
 </ul>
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
