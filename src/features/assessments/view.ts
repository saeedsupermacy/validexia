// src/features/assessments/view.ts
import {
 ASSESSMENT_STATUSES,
 type ApiAssessment,
 type ApiAssessmentStatus,
} from './api';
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
