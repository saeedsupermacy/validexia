// src/features/outcomes-review/service.ts
import {
 outcomesReviewApi,
 type ApiOutcomeReview,
 type ApiReviewCapability,
 type EffectivenessClassification,
 type ExecutionClassification,
} from './api';
import { ensureTenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';

/**
 * Adapter seam between the outcomes review UI and the real backend (M3.20).
 * No demo data and no fallback: the review is a read-only derived projection,
 * server records are validated before rendering, and unknown or unsupported
 * areas are shown as unknown — never filled in.
 */

export const REVIEW_NOTICE =
 'Read-only reconciliation. Execution outcome, operational outcome, effectiveness evidence, and causal attribution are separate: a completed action is not a resolved finding, a closed plan is not decreased risk, and attached evidence is not proof an outcome occurred.';

export const CLASSIFICATION_LABELS: Record<ExecutionClassification, string> = {
 SUCCEEDED: 'Succeeded',
 FAILED: 'Failed',
 BLOCKED: 'Blocked',
 CANCELLED: 'Cancelled',
 AUTHORIZED_NOT_EXECUTED: 'Authorized, not executed',
 EXECUTING: 'Executing',
 UNKNOWN: 'Unknown',
};

export const EFFECTIVENESS_LABELS: Record<EffectivenessClassification, string> = {
 DOCUMENTED_POSITIVE_CHANGE: 'Documented positive change',
 NO_CHANGE: 'No change',
 NEGATIVE_CHANGE: 'Negative change',
 INSUFFICIENT_EVIDENCE: 'Insufficient evidence',
 NOT_ASSESSED: 'Not assessed',
};

export const OUTSTANDING_LABELS: Record<string, string> = {
 PACKAGE_NOT_APPROVED: 'Package not approved',
 NO_EXECUTION_PLAN: 'No execution plan',
 NO_INSTRUCTIONS: 'No instructions',
 PLAN_INCOMPLETE: 'Execution plan incomplete',
 PROPOSED_NOT_AUTHORIZED: 'Proposed, not authorized',
 AUTHORIZED_NOT_EXECUTED: 'Authorized, not executed',
 INSTRUCTION_FAILED: 'Instruction failed',
 INSTRUCTION_BLOCKED: 'Instruction blocked',
 INSTRUCTION_EXECUTING: 'Instruction executing',
 RESULT_MISSING: 'Result missing',
 LINK_UNVERIFIABLE: 'Link unverifiable',
 REMEDIATION_PLAN_OPEN: 'Remediation plan open',
 REMEDIATION_PLAN_OVERDUE: 'Remediation plan overdue',
 ACTION_OPEN: 'Action open',
 ACTION_BLOCKED: 'Action blocked',
 ACTION_OVERDUE: 'Action overdue',
 MONITORING_REVIEW_OVERDUE: 'Monitoring review overdue',
 EVENT_UNRESOLVED: 'Risk event unresolved',
 NO_EVIDENCE_LINKED: 'No evidence linked',
 EFFECTIVENESS_NOT_ESTABLISHABLE: 'Effectiveness not establishable',
};

const CLASSIFICATIONS = Object.keys(CLASSIFICATION_LABELS);
const EFFECTIVENESS = Object.keys(EFFECTIVENESS_LABELS);

function asRecord(raw: unknown, what: string): Record<string, unknown> {
 if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) {
 throw new Error(`${what} is not an object`);
 }
 return raw as Record<string, unknown>;
}

function asArray(raw: unknown, what: string): unknown[] {
 if (!Array.isArray(raw)) {
 throw new Error(`${what} is not a list`);
 }
 return raw;
}

export function parseReview(raw: unknown): ApiOutcomeReview {
 const review = asRecord(raw, 'outcome review');
 for (const section of [
 'decisionContext',
 'executionSummary',
 'instructions',
 'remediation',
 'monitoring',
 'riskEvents',
 'evidence',
 'outstanding',
 'effectiveness',
 'assessments',
 'coverage',
 'limitations',
 ]) {
 if (!(section in review)) {
 throw new Error(`outcome review is missing ${section}`);
 }
 }
 const effectiveness = asRecord(review.effectiveness, 'effectiveness');
 if (!EFFECTIVENESS.includes(String(effectiveness.classification))) {
 throw new Error(`unknown effectiveness classification ${String(effectiveness.classification)}`);
 }
 if (effectiveness.causalAttribution !== 'NOT_ESTABLISHED'
 && effectiveness.causalAttribution !== 'ESTABLISHED') {
 throw new Error(`unknown causal attribution ${String(effectiveness.causalAttribution)}`);
 }
 for (const instruction of asArray(review.instructions, 'instructions')) {
 const record = asRecord(instruction, 'instruction review');
 if (!CLASSIFICATIONS.includes(String(record.classification))) {
 throw new Error(`unknown execution classification ${String(record.classification)}`);
 }
 }
 return raw as ApiOutcomeReview;
}

export async function loadReview(packageId: string, signal?: AbortSignal): Promise<ApiOutcomeReview> {
 await ensureTenantContext();
 return parseReview(await outcomesReviewApi.review(packageId, signal));
}

export async function loadCapabilities(signal?: AbortSignal): Promise<ApiReviewCapability[]> {
 await ensureTenantContext();
 const raw = await outcomesReviewApi.capabilities(signal);
 return asArray(raw, 'capabilities') as ApiReviewCapability[];
}

export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}
