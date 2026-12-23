// src/features/assessments/AssessmentDetailWorkspace.tsx
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ArrowLeft, ShieldAlert } from 'lucide-react';
import { Card, CardHeader, CardTitle, CardContent, Button } from '../../shared/ui/core';
import { LatestRequestScope } from '../access-grants/latestRequest';
import { userLabel } from '../access-grants/service';
import {
 loadAssessment,
 loadAssessmentClaims,
 loadAssessmentFindings,
 loadAssessmentVendors,
 setAssessmentStatus,
 apiErrorMessage,
} from './service';
import type {
 ApiAssessment,
 ApiAssessmentStatus,
 ApiClaim,
 ApiFinding,
} from './api';
import { FindingBadge, FindingCitation } from './finding-ui';
import { DocumentEvidenceSection } from '../documents/DocumentEvidenceSection';
import type { ApiVendor } from '../vendors/api';
import { StatusBadge } from './AssessmentsWorkspace';
import {
 vendorNameMap,
 vendorDisplayName,
 formatInstant,
 nextStatuses,
 FINDING_STATUS_BADGE,
 FINDING_TYPE_BADGE,
 SEVERITY_BADGE,
} from './view';

/**
 * Assessment Detail — connected to the real assessments backend
 * (M3.2). Opens by the assessment's actual ID and loads the
 * assessment, its claims, and its findings through the M3.1 service
 * layer. Findings are shown with their real type, the server-computed
 * severity, their status, and the citation fields the server resolved
 * — nothing is bucketed into invented due-diligence categories, and
 * finding decisions are not made here (that is the analyst-review
 * slice). Lifecycle moves go through the server, which enforces the
 * V15 transition table; the returned view replaces local state.
 */

export interface AssessmentDetailWorkspaceProps {
 assessmentId: string;
 onBack: () => void;
}

export function AssessmentDetailWorkspace({ assessmentId, onBack }: AssessmentDetailWorkspaceProps) {
 const [assessment, setAssessment] = useState<ApiAssessment | null>(null);
 const [claims, setClaims] = useState<ApiClaim[] | null>(null);
 const [findings, setFindings] = useState<ApiFinding[] | null>(null);
 const [vendors, setVendors] = useState<ApiVendor[]>([]);
 const [loadError, setLoadError] = useState<string | null>(null);
 const [savingStatus, setSavingStatus] = useState<ApiAssessmentStatus | null>(null);
 const [statusError, setStatusError] = useState<string | null>(null);

 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();

 const load = useCallback(() => {
 const scope = scopeRef.current;
 if (!scope) return;
 const request = scope.begin();
 setLoadError(null);
 Promise.all([
 loadAssessment(assessmentId, request.signal),
 loadAssessmentClaims(assessmentId, request.signal),
 loadAssessmentFindings(assessmentId, request.signal),
 loadAssessmentVendors(request.signal),
 ])
 .then(([a, c, f, v]) => {
 if (!request.isLatest()) return;
 setAssessment(a);
 setClaims(c);
 setFindings(f);
 setVendors(v);
 })
 .catch((error: unknown) => {
 if (!request.isLatest()) return;
 // A failed load is an error state — never an empty result.
 setLoadError(apiErrorMessage(error));
 });
 }, [assessmentId]);

 useEffect(() => { load(); }, [load]);
 // Switching assessments or unmounting invalidates any in-flight load.
 useEffect(() => () => scopeRef.current?.abort(), [assessmentId]);

 const names = useMemo(() => vendorNameMap(vendors), [vendors]);

 const handleStatus = async (next: ApiAssessmentStatus) => {
 if (!assessment || savingStatus) return;
 setSavingStatus(next);
 setStatusError(null);
 try {
 const updated = await setAssessmentStatus(assessment.id, next);
 // Server-authoritative: the returned view replaces local state.
 setAssessment(updated);
 } catch (error) {
 setStatusError(apiErrorMessage(error));
 } finally {
 setSavingStatus(null);
 }
 };

 return (
 <div className="space-y-6 max-w-7xl mx-auto pb-28 animate-in fade-in duration-300">
 <div className="flex items-center gap-3">
 <Button variant="secondary" size="sm" onClick={onBack}>
 <ArrowLeft aria-hidden="true" size={14} className="mr-1.5" /> Back to Portfolio
 </Button>
 </div>

 {assessment === null && loadError && (
 <Card className="shadow-sm">
 <CardContent className="p-6 text-center space-y-3">
 <p className="text-sm font-semibold text-text-primary">This assessment could not be loaded</p>
 <p className="text-sm text-text-secondary">{loadError}</p>
 <Button variant="primary" size="sm" onClick={() => load()}>Retry</Button>
 </CardContent>
 </Card>
 )}

 {assessment === null && !loadError && (
 <Card className="shadow-sm">
 <CardContent className="p-6 text-center">
 <p className="text-sm text-text-secondary">Loading assessment…</p>
 </CardContent>
 </Card>
 )}

 {assessment !== null && (
 <>
 <div className="border-b border-border pb-6">
 <p className="text-[11px] font-semibold uppercase tracking-wider text-text-tertiary">Assessment</p>
 <h1 className="text-page-title mt-1">{vendorDisplayName(assessment.vendorId, names)}</h1>
 <p className="text-sm text-text-secondary mt-1 font-mono">ID {assessment.id}</p>
 <div className="flex flex-wrap items-center gap-x-6 gap-y-2 mt-3 text-xs text-text-secondary">
 <span>Created by {userLabel(assessment.createdByUserId)}</span>
 <span>Created {formatInstant(assessment.createdAt)}</span>
 <span>Updated {formatInstant(assessment.updatedAt)}</span>
 </div>
 </div>

 {loadError && (
 <div role="alert" className="rounded-lg border border-status-warning/40 bg-status-warning/10 px-4 py-3 text-sm text-text-primary flex flex-wrap items-center justify-between gap-3">
 <span>The latest refresh failed ({loadError}). Showing the last successfully loaded data — it may be stale.</span>
 <Button variant="secondary" size="sm" onClick={() => load()}>Retry</Button>
 </div>
 )}

 <Card className="shadow-sm">
 <CardHeader>
 <CardTitle>Lifecycle</CardTitle>
 </CardHeader>
 <CardContent className="space-y-4">
 <div className="flex items-center gap-3">
 <span className="text-xs font-semibold text-text-secondary uppercase tracking-wider">Status</span>
 <StatusBadge status={assessment.status} />
 </div>
 {nextStatuses(assessment.status).length > 0 ? (
 <div className="flex flex-wrap items-center gap-2">
 {nextStatuses(assessment.status).map(next => (
 <Button
 key={next}
 variant={next === 'Rejected' ? 'secondary' : 'primary'}
 size="sm"
 disabled={savingStatus !== null}
 onClick={() => handleStatus(next)}
 >
 {savingStatus === next ? 'Saving…' : `Move to ${next}`}
 </Button>
 ))}
 </div>
 ) : (
 <p className="text-sm text-text-secondary">
 {assessment.status} is a terminal status — no further lifecycle moves are possible.
 </p>
 )}
 {statusError && (
 <p role="alert" className="text-sm text-risk-critical">{statusError}</p>
 )}
 </CardContent>
 </Card>

 <Card className="shadow-sm">
 <CardHeader>
 <CardTitle>Claims ({claims?.length ?? 0})</CardTitle>
 </CardHeader>
 <CardContent>
 {claims === null ? (
 <p className="text-sm text-text-secondary">Loading claims…</p>
 ) : claims.length === 0 ? (
 <p className="text-sm text-text-secondary">
 No claims are recorded for this assessment yet. Claims are the vendor's questionnaire
 answers, recorded on the assessment before they can be compared against evidence.
 </p>
 ) : (
 <ul className="divide-y divide-border-subtle">
 {claims.map(claim => (
 <li key={claim.id} className="py-3">
 <p className="text-sm font-semibold text-text-primary">{claim.questionText}</p>
 <p className="text-sm text-text-secondary mt-1 whitespace-pre-wrap">{claim.answerText}</p>
 <p className="text-[11px] text-text-tertiary mt-1">Recorded {formatInstant(claim.createdAt)}</p>
 </li>
 ))}
 </ul>
 )}
 </CardContent>
 </Card>

 <Card className="shadow-sm">
 <CardHeader>
 <CardTitle>Findings ({findings?.length ?? 0})</CardTitle>
 </CardHeader>
 <CardContent>
 {findings === null ? (
 <p className="text-sm text-text-secondary">Loading findings…</p>
 ) : findings.length === 0 ? (
 <p className="text-sm text-text-secondary">
 No findings are recorded for this assessment yet. A finding states how evidence bears on
 one claim, with a severity the server computes from its type.
 </p>
 ) : (
 <ul className="space-y-4">
 {findings.map(finding => (
 <li key={finding.id} className="rounded-lg border border-border-subtle p-4 space-y-3">
 <div className="flex flex-wrap items-center gap-2">
 <ShieldAlert aria-hidden="true" size={14} className="text-text-tertiary" />
 <span className="text-sm font-bold text-text-primary">{finding.title}</span>
 </div>
 <div className="flex flex-wrap items-center gap-2">
 <FindingBadge className={FINDING_TYPE_BADGE[finding.findingType]}>{finding.findingType}</FindingBadge>
 <FindingBadge className={SEVERITY_BADGE[finding.severity]}>{`${finding.severity} severity`}</FindingBadge>
 <FindingBadge className={FINDING_STATUS_BADGE[finding.status]}>{finding.status}</FindingBadge>
 </div>
 <p className="text-sm text-text-secondary whitespace-pre-wrap">{finding.explanation}</p>
 <FindingCitation finding={finding} />
 {finding.status !== 'Pending Approval' && finding.status !== 'Draft' && (
 <p className="text-[11px] text-text-tertiary">
 Decided by {userLabel(finding.decidedByUserId)}
 {finding.decidedAt && <> · {formatInstant(finding.decidedAt)}</>}
 {finding.decisionReason && <> · Reason: {finding.decisionReason}</>}
 </p>
 )}
 <p className="text-[11px] text-text-tertiary">
 Created {formatInstant(finding.createdAt)} · Updated {formatInstant(finding.updatedAt)}
 </p>
 </li>
 ))}
 </ul>
 )}
 </CardContent>
 </Card>
 <DocumentEvidenceSection targetType="ASSESSMENT" targetId={assessment.id} />
 </>
 )}
 </div>
 );
}
