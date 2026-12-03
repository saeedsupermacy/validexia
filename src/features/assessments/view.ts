// src/features/assessments/view.ts
import {
 ASSESSMENT_STATUSES,
 type ApiAssessment,
 type ApiAssessmentStatus,
 type ApiFinding,
 type ApiFindingStatus,
 type ApiFindingType,
 type ApiSeverity,
} from './api';

/** Badge tones for the server's severity values. */
export const SEVERITY_BADGE: Record<ApiSeverity, string> = {
 Critical: 'bg-risk-critical/10 text-risk-critical',
 High: 'bg-risk-high/10 text-risk-high',
 Medium: 'bg-status-warning/10 text-status-warning',
 Low: 'bg-status-success/10 text-status-success',
};

/** Badge tones for the server's finding lifecycle values. */
export const FINDING_STATUS_BADGE: Record<ApiFindingStatus, string> = {
 Draft: 'bg-black/[0.04] dark:bg-white/[0.06] text-text-secondary',
 'Pending Approval': 'bg-status-warning/10 text-status-warning',
 Approved: 'bg-status-success/10 text-status-success',
 Rejected: 'bg-risk-critical/10 text-risk-critical',
};

/** Badge tones for the server's finding type values. */
export const FINDING_TYPE_BADGE: Record<ApiFindingType, string> = {
 Supported: 'bg-status-success/10 text-status-success',
 Unsupported: 'bg-risk-high/10 text-risk-high',
 Contradictory: 'bg-risk-critical/10 text-risk-critical',
 Missing: 'bg-status-warning/10 text-status-warning',
};
import type { ApiVendor } from '../vendors/api';

/**
 * Pure view helpers for the connected Assessments screens. Everything
 * here derives from real API records only — the backend model has no
 * progress, deadline, owner, coverage, or risk-score fields, and none
 * are fabricated here.
 */

/** vendorId → display name, from the tenant's real vendor records. */
export function vendorNameMap(vendors: ApiVendor[]): Map<string, string> {
 return new Map(vendors.map(v => [v.id, v.name]));
}

/** Short, honest label for an id — never an invented name. */
export function shortId(id: string): string {
 return id.length > 8 ? `${id.slice(0, 8)}…` : id;
}

/** The vendor's real name when the directory knows it; otherwise a
 *  short-id fallback that claims nothing about the vendor. */
export function vendorDisplayName(vendorId: string, names: Map<string, string>): string {
 return names.get(vendorId) ?? `Vendor ${shortId(vendorId)}`;
}

/** Format an ISO instant for display; an unparseable value shows —. */
export function formatInstant(iso: string): string {
 const date = new Date(iso);
 return Number.isNaN(date.getTime())
 ? '—'
 : date.toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });
}

/**
 * Search + status filtering over the real records. Search matches the
 * resolved vendor name, the vendor id, the assessment id, and the
 * status text. Status filtering is exact against the backend's four
 * lifecycle values.
 */
export function filterAssessments(
 assessments: ApiAssessment[],
 names: Map<string, string>,
 query: string,
 status: ApiAssessmentStatus | 'All',
): ApiAssessment[] {
 const q = query.trim().toLowerCase();
 return assessments.filter(a => {
 if (status !== 'All' && a.status !== status) return false;
 if (!q) return true;
 return vendorDisplayName(a.vendorId, names).toLowerCase().includes(q)
 || a.vendorId.toLowerCase().includes(q)
 || a.id.toLowerCase().includes(q)
 || a.status.toLowerCase().includes(q);
 });
}

/** Honest per-status counts over the real records. */
export function countByStatus(
 assessments: ApiAssessment[],
): Record<ApiAssessmentStatus, number> {
 const counts = Object.fromEntries(
 ASSESSMENT_STATUSES.map(s => [s, 0]),
 ) as Record<ApiAssessmentStatus, number>;
 for (const a of assessments) counts[a.status] += 1;
 return counts;
}

/**
 * The list after a successful creation: the SERVER-RETURNED record
 * goes first, and any older copy of the same id is dropped. Nothing
 * about the record is constructed client-side.
 */
export function withCreatedAssessment(
 assessments: ApiAssessment[] | null,
 created: ApiAssessment,
): ApiAssessment[] {
 if (assessments === null) return [created];
 return [created, ...assessments.filter(a => a.id !== created.id)];
}

/** One finding awaiting human review, with the assessment and vendor
 *  context a reviewer needs to judge it. */
export interface ReviewQueueItem {
 finding: ApiFinding;
 assessmentId: string;
 assessmentStatus: ApiAssessmentStatus;
 vendorId: string;
 vendorName: string;
}

/**
 * Build the analyst-review queue from real records: every UNDECIDED
 * finding — status 'Draft' or 'Pending Approval', exactly the set
 * the server's decision update matches — with its assessment and
 * vendor context attached, oldest first so the queue is worked in
 * the order findings arrived. The application service creates
 * findings as Pending Approval, but the data model admits Draft
 * (the findings table defaults status to 'Draft' and the create
 * function accepts it), so a Draft finding is a real decidable
 * state and must not be hidden from reviewers.
 */
export function buildReviewQueue(
 assessments: ApiAssessment[],
 findingsByAssessment: Map<string, ApiFinding[]>,
 names: Map<string, string>,
): ReviewQueueItem[] {
 const items: ReviewQueueItem[] = [];
 for (const assessment of assessments) {
 const findings = findingsByAssessment.get(assessment.id) ?? [];
 for (const finding of findings) {
 if (!isDecidable(finding)) continue;
 items.push({
 finding,
 assessmentId: assessment.id,
 assessmentStatus: assessment.status,
 vendorId: assessment.vendorId,
 vendorName: vendorDisplayName(assessment.vendorId, names),
 });
 }
 }
 items.sort((a, b) => a.finding.createdAt.localeCompare(b.finding.createdAt));
 return items;
}

/** A finding may be decided only while it is undecided — 'Draft' or
 *  'Pending Approval', the exact pair the server's decide_finding
 *  update matches. The server re-enforces this; this guard keeps
 *  already-decided findings from ever being offered a decision
 *  control and keeps no decidable finding out of the queue. */
export function isDecidable(finding: ApiFinding): boolean {
 return finding.status === 'Pending Approval' || finding.status === 'Draft';
}

/** Whether a decision submission may start: the finding must still be
 *  decidable and no other decision may be in flight. This is the
 *  duplicate-submission guard the review UI consults before every
 *  submit. */
export function canSubmitDecision(
 decidingFindingId: string | null,
 finding: ApiFinding,
): boolean {
 return decidingFindingId === null && isDecidable(finding);
}

/** The queue after the server confirms a decision: the decided
 *  finding leaves the queue (its server-returned view is shown in
 *  the decided list instead). Nothing is removed on an unconfirmed
 *  or optimistic basis. */
export function applyDecisionToQueue(
 queue: ReviewQueueItem[],
 decidedFindingId: string,
): ReviewQueueItem[] {
 return queue.filter(item => item.finding.id !== decidedFindingId);
}

/**
 * The legal next lifecycle states, mirroring the transition table the
 * backend enforces in V15: Draft → In Review / Rejected; In Review →
 * Approved / Rejected; Approved and Rejected are terminal. The server
 * re-enforces every move; this only decides which buttons to offer.
 */
export function nextStatuses(status: ApiAssessmentStatus): ApiAssessmentStatus[] {
 switch (status) {
 case 'Draft': return ['In Review', 'Rejected'];
 case 'In Review': return ['Approved', 'Rejected'];
 default: return [];
 }
}
