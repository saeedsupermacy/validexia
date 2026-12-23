// src/features/scenario-decisions/service.ts
import {
 scenarioDecisionsApi,
 type ApiComparisonSnapshot,
 type ApiDecisionPackage,
 type ApiPackageDecision,
 type ApiPackageDetail,
 type ApiPackageEvidence,
 type ApiPackagePage,
 type ApiPackageSummary,
 type ApiSnapshotImpact,
 type ApiSnapshotScenario,
 type ApiSubmissionVersion,
 type CreatePackageBody,
 type PackageDecisionType,
 type PackageListQuery,
 type PackageStatus,
 type ProposedDisposition,
 type UpdateDraftBody,
} from './api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';

/**
 * Adapter seam between the scenario decision package UI and the real backend
 * (M3.18). No demo data and no fallback: loads surface honestly, server
 * records are validated before rendering (including that the snapshot is
 * labelled historical and refused scenarios carry their refusal), and
 * mutations are reflected only after the server confirms them.
 */

export const PACKAGE_STATUS_LABELS: Record<PackageStatus, string> = {
 DRAFT: 'Draft',
 SUBMITTED: 'Submitted for review',
 CHANGES_REQUESTED: 'Changes requested',
 APPROVED: 'Preparation approved',
 REJECTED: 'Preparation rejected',
 WITHDRAWN: 'Withdrawn',
};

export const DISPOSITION_LABELS: Record<ProposedDisposition, string> = {
 MONITOR: 'Monitor (proposal)',
 INVESTIGATE: 'Investigate (proposal)',
 PREPARE_REMEDIATION: 'Prepare remediation (proposal)',
 CONSIDER_RISK_ACCEPTANCE: 'Consider risk acceptance (proposal only)',
 NO_ACTION_PROPOSED: 'No action proposed',
 OTHER: 'Other (proposal)',
};

export const PACKAGE_DECISION_LABELS: Record<PackageDecisionType, string> = {
 APPROVE_PREPARATION: 'Preparation approved',
 REJECT_PREPARATION: 'Preparation rejected',
 REQUEST_CHANGES: 'Changes requested',
};

/** Verbatim acknowledgement the preparer must confirm before submission. */
export const LIMITATIONS_ACKNOWLEDGEMENT =
 'I understand these simulations are not production changes, carry no probability or '
 + 'financial-loss estimate, rest on possibly incomplete recorded data, and involve no '
 + 'external monitoring. Approving this package authorizes no execution.';

const STATUSES = Object.keys(PACKAGE_STATUS_LABELS);
const DISPOSITIONS = Object.keys(DISPOSITION_LABELS);
const DECISION_TYPES = Object.keys(PACKAGE_DECISION_LABELS);

function asRecord(raw: unknown, what: string): Record<string, unknown> {
 if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) {
 throw new Error(`${what} is not an object`);
 }
 return raw as Record<string, unknown>;
}

function requireString(record: Record<string, unknown>, field: string, what: string): string {
 const value = record[field];
 if (typeof value !== 'string' || value.length === 0) {
 throw new Error(`${what} is missing a valid ${field}`);
 }
 return value;
}

function nullableString(record: Record<string, unknown>, field: string, what: string): string | null {
 const value = record[field];
 if (value === null || value === undefined) return null;
 if (typeof value !== 'string') throw new Error(`${what} has an invalid ${field}`);
 return value;
}

function requireNumber(record: Record<string, unknown>, field: string, what: string): number {
 const value = record[field];
 if (typeof value !== 'number' || !Number.isFinite(value)) {
 throw new Error(`${what} is missing a valid ${field}`);
 }
 return value;
}

function nullableNumber(record: Record<string, unknown>, field: string, what: string): number | null {
 const value = record[field];
 if (value === null || value === undefined) return null;
 if (typeof value !== 'number' || !Number.isFinite(value)) {
 throw new Error(`${what} has an invalid ${field}`);
 }
 return value;
}

function requireBoolean(record: Record<string, unknown>, field: string, what: string): boolean {
 const value = record[field];
 if (typeof value !== 'boolean') throw new Error(`${what} is missing a valid ${field}`);
 return value;
}

function stringList(raw: unknown, what: string): string[] {
 if (!Array.isArray(raw) || raw.some(item => typeof item !== 'string')) {
 throw new Error(`${what} is not a list of strings`);
 }
 return raw as string[];
}

function parseStatus(record: Record<string, unknown>, what: string): PackageStatus {
 const status = requireString(record, 'status', what);
 if (!STATUSES.includes(status)) throw new Error(`${what} has an unknown status ${status}`);
 return status as PackageStatus;
}

function parseDisposition(
 record: Record<string, unknown>,
 what: string,
 required: boolean,
): ProposedDisposition | null {
 const value = nullableString(record, 'proposedDisposition', what);
 if (value === null) {
 if (required) throw new Error(`${what} is missing a proposed disposition`);
 return null;
 }
 if (!DISPOSITIONS.includes(value)) {
 throw new Error(`${what} has an unknown proposed disposition ${value}`);
 }
 return value as ProposedDisposition;
}

export function parseSummary(raw: unknown): ApiPackageSummary {
 const record = asRecord(raw, 'decision package summary');
 return {
 id: requireString(record, 'id', 'decision package summary'),
 tenantId: requireString(record, 'tenantId', 'decision package summary'),
 title: requireString(record, 'title', 'decision package summary'),
 status: parseStatus(record, 'decision package summary'),
 proposedDisposition: parseDisposition(record, 'decision package summary', false),
 createdByUserId: requireString(record, 'createdByUserId', 'decision package summary'),
 ownerUserId: requireString(record, 'ownerUserId', 'decision package summary'),
 reviewerUserId: nullableString(record, 'reviewerUserId', 'decision package summary'),
 comparisonGeneratedAt: requireString(record, 'comparisonGeneratedAt', 'decision package summary'),
 scenarioCount: requireNumber(record, 'scenarioCount', 'decision package summary'),
 comparisonComplete: requireBoolean(record, 'comparisonComplete', 'decision package summary'),
 evidenceCount: requireNumber(record, 'evidenceCount', 'decision package summary'),
 version: requireNumber(record, 'version', 'decision package summary'),
 submissionVersion: requireNumber(record, 'submissionVersion', 'decision package summary'),
 submittedByUserId: nullableString(record, 'submittedByUserId', 'decision package summary'),
 submittedAt: nullableString(record, 'submittedAt', 'decision package summary'),
 createdAt: requireString(record, 'createdAt', 'decision package summary'),
 updatedAt: requireString(record, 'updatedAt', 'decision package summary'),
 };
}

function parseSnapshotScenario(raw: unknown): ApiSnapshotScenario {
 const record = asRecord(raw, 'snapshot scenario');
 const status = requireString(record, 'status', 'snapshot scenario');
 if (status !== 'COMPLETED' && status !== 'REFUSED') {
 throw new Error('snapshot scenario has an unknown status');
 }
 let refusal: ApiSnapshotScenario['refusal'] = null;
 if (record.refusal !== null && record.refusal !== undefined) {
 const refusalRecord = asRecord(record.refusal, 'snapshot refusal');
 refusal = {
 code: requireString(refusalRecord, 'code', 'snapshot refusal'),
 message: requireString(refusalRecord, 'message', 'snapshot refusal'),
 };
 }
 if ((status === 'REFUSED') !== (refusal !== null)) {
 throw new Error('snapshot scenario refusal does not match its status');
 }
 if (!Array.isArray(record.affectedCountsByCategory)) {
 throw new Error('snapshot scenario is missing affected counts');
 }
 let completeness: ApiSnapshotScenario['completeness'] = null;
 if (record.completeness !== null && record.completeness !== undefined) {
 const completenessRecord = asRecord(record.completeness, 'snapshot completeness');
 completeness = {
 complete: requireBoolean(completenessRecord, 'complete', 'snapshot completeness'),
 limitations: stringList(completenessRecord.limitations, 'snapshot completeness limitations'),
 };
 }
 let resultSummary: ApiSnapshotScenario['resultSummary'] = null;
 if (record.resultSummary !== null && record.resultSummary !== undefined) {
 const summaryRecord = asRecord(record.resultSummary, 'snapshot result summary');
 resultSummary = {
 hypotheticalStatement: requireString(summaryRecord, 'hypotheticalStatement', 'snapshot result summary'),
 assumptions: stringList(summaryRecord.assumptions, 'snapshot assumptions'),
 directEffectCount: requireNumber(summaryRecord, 'directEffectCount', 'snapshot result summary'),
 downstreamEffectCount: requireNumber(summaryRecord, 'downstreamEffectCount', 'snapshot result summary'),
 boundsNote: requireString(summaryRecord, 'boundsNote', 'snapshot result summary'),
 };
 }
 if (status === 'REFUSED' && resultSummary !== null) {
 throw new Error('refused snapshot scenario must not carry a result summary');
 }
 return {
 scenarioId: requireString(record, 'scenarioId', 'snapshot scenario'),
 name: requireString(record, 'name', 'snapshot scenario'),
 scenarioType: requireString(record, 'scenarioType', 'snapshot scenario'),
 targetId: requireString(record, 'targetId', 'snapshot scenario'),
 targetName: nullableString(record, 'targetName', 'snapshot scenario'),
 newMateriality: nullableString(record, 'newMateriality', 'snapshot scenario'),
 status,
 refusal,
 affectedCountsByCategory: record.affectedCountsByCategory as ApiSnapshotScenario['affectedCountsByCategory'],
 totalAffectedRecords: nullableNumber(record, 'totalAffectedRecords', 'snapshot scenario'),
 completeness,
 limitations: stringList(record.limitations, 'snapshot scenario limitations'),
 sourceRefs: stringList(record.sourceRefs, 'snapshot scenario source refs'),
 resultSummary,
 };
}

function parseSnapshotImpact(raw: unknown): ApiSnapshotImpact {
 const record = asRecord(raw, 'snapshot impact');
 if (!Array.isArray(record.membership)) {
 throw new Error('snapshot impact is missing membership');
 }
 return {
 category: requireString(record, 'category', 'snapshot impact'),
 recordId: requireString(record, 'recordId', 'snapshot impact'),
 label: requireString(record, 'label', 'snapshot impact'),
 presentInScenarioIds: stringList(record.presentInScenarioIds, 'snapshot impact present-in'),
 membership: record.membership as ApiSnapshotImpact['membership'],
 sourceRefs: stringList(record.sourceRefs, 'snapshot impact source refs'),
 };
}

/** Fail-closed validation of the stored historical snapshot before it renders. */
export function parseSnapshot(raw: unknown): ApiComparisonSnapshot {
 const record = asRecord(raw, 'comparison snapshot');
 if (record.schemaVersion !== 1) {
 throw new Error('comparison snapshot has an unsupported schema version');
 }
 if (record.kind !== 'SCENARIO_COMPARISON_SNAPSHOT') {
 throw new Error('comparison snapshot kind is not recognized');
 }
 if (record.historical !== true) {
 throw new Error('comparison snapshot is not labelled historical');
 }
 if (!Array.isArray(record.scenarios)
 || record.scenarios.length < 2 || record.scenarios.length > 4
 || !Array.isArray(record.shared) || !Array.isArray(record.scenarioSpecific)
 || !Array.isArray(record.quantitativeDifferences)) {
 throw new Error('comparison snapshot is missing scenario or impact lists');
 }
 const consistency = asRecord(record.sourceConsistency, 'snapshot source consistency');
 const completeness = asRecord(record.completeness, 'snapshot completeness');
 const truncation = asRecord(record.truncation, 'snapshot truncation');
 return {
 schemaVersion: 1,
 kind: 'SCENARIO_COMPARISON_SNAPSHOT',
 historical: true,
 historicalNote: requireString(record, 'historicalNote', 'comparison snapshot'),
 notice: requireString(record, 'notice', 'comparison snapshot'),
 comparisonId: requireString(record, 'comparisonId', 'comparison snapshot'),
 generatedAt: requireString(record, 'generatedAt', 'comparison snapshot'),
 scenarios: record.scenarios.map(parseSnapshotScenario),
 shared: record.shared.map(parseSnapshotImpact),
 scenarioSpecific: record.scenarioSpecific.map(parseSnapshotImpact),
 quantitativeDifferences: record.quantitativeDifferences as ApiComparisonSnapshot['quantitativeDifferences'],
 sourceConsistency: {
 sharedSnapshot: requireBoolean(consistency, 'sharedSnapshot', 'snapshot source consistency'),
 snapshotRecords: requireNumber(consistency, 'snapshotRecords', 'snapshot source consistency'),
 description: requireString(consistency, 'description', 'snapshot source consistency'),
 },
 completeness: {
 complete: requireBoolean(completeness, 'complete', 'snapshot completeness'),
 refusedScenarioIds: stringList(completeness.refusedScenarioIds, 'snapshot refused scenarios'),
 incompleteScenarioIds: stringList(completeness.incompleteScenarioIds, 'snapshot incomplete scenarios'),
 limitations: stringList(completeness.limitations, 'snapshot completeness limitations'),
 },
 limitations: stringList(record.limitations, 'snapshot limitations'),
 sourceRefs: stringList(record.sourceRefs, 'snapshot source refs'),
 truncation: {
 sharedImpactsTotal: requireNumber(truncation, 'sharedImpactsTotal', 'snapshot truncation'),
 sharedImpactsOmitted: requireNumber(truncation, 'sharedImpactsOmitted', 'snapshot truncation'),
 scenarioSpecificImpactsTotal: requireNumber(truncation, 'scenarioSpecificImpactsTotal', 'snapshot truncation'),
 scenarioSpecificImpactsOmitted: requireNumber(truncation, 'scenarioSpecificImpactsOmitted', 'snapshot truncation'),
 effectsPerMembershipCap: requireNumber(truncation, 'effectsPerMembershipCap', 'snapshot truncation'),
 sourceRefsPerImpactCap: requireNumber(truncation, 'sourceRefsPerImpactCap', 'snapshot truncation'),
 },
 };
}

export function parsePackage(raw: unknown): ApiDecisionPackage {
 const record = asRecord(raw, 'decision package');
 return {
 id: requireString(record, 'id', 'decision package'),
 tenantId: requireString(record, 'tenantId', 'decision package'),
 title: requireString(record, 'title', 'decision package'),
 description: nullableString(record, 'description', 'decision package'),
 status: parseStatus(record, 'decision package'),
 comparisonSnapshot: parseSnapshot(record.comparisonSnapshot),
 comparisonGeneratedAt: requireString(record, 'comparisonGeneratedAt', 'decision package'),
 createdByUserId: requireString(record, 'createdByUserId', 'decision package'),
 ownerUserId: requireString(record, 'ownerUserId', 'decision package'),
 reviewerUserId: nullableString(record, 'reviewerUserId', 'decision package'),
 proposedDisposition: parseDisposition(record, 'decision package', false),
 summary: nullableString(record, 'summary', 'decision package'),
 observations: nullableString(record, 'observations', 'decision package'),
 limitationsAcknowledged: requireBoolean(record, 'limitationsAcknowledged', 'decision package'),
 nextSteps: nullableString(record, 'nextSteps', 'decision package'),
 rationale: nullableString(record, 'rationale', 'decision package'),
 version: requireNumber(record, 'version', 'decision package'),
 submissionVersion: requireNumber(record, 'submissionVersion', 'decision package'),
 submittedByUserId: nullableString(record, 'submittedByUserId', 'decision package'),
 submittedAt: nullableString(record, 'submittedAt', 'decision package'),
 withdrawnByUserId: nullableString(record, 'withdrawnByUserId', 'decision package'),
 withdrawnAt: nullableString(record, 'withdrawnAt', 'decision package'),
 evidenceCount: requireNumber(record, 'evidenceCount', 'decision package'),
 createdAt: requireString(record, 'createdAt', 'decision package'),
 updatedAt: requireString(record, 'updatedAt', 'decision package'),
 };
}

function parseEvidence(raw: unknown): ApiPackageEvidence {
 const record = asRecord(raw, 'package evidence');
 return {
 linkId: requireString(record, 'linkId', 'package evidence'),
 documentId: requireString(record, 'documentId', 'package evidence'),
 fileName: requireString(record, 'fileName', 'package evidence'),
 fileType: requireString(record, 'fileType', 'package evidence'),
 fileSize: requireNumber(record, 'fileSize', 'package evidence'),
 processingStatus: requireString(record, 'processingStatus', 'package evidence'),
 uploadedByUserId: nullableString(record, 'uploadedByUserId', 'package evidence'),
 documentCreatedAt: requireString(record, 'documentCreatedAt', 'package evidence'),
 linkedByUserId: requireString(record, 'linkedByUserId', 'package evidence'),
 linkedAt: requireString(record, 'linkedAt', 'package evidence'),
 unlinkedByUserId: nullableString(record, 'unlinkedByUserId', 'package evidence'),
 unlinkedAt: nullableString(record, 'unlinkedAt', 'package evidence'),
 };
}

export function parseDecision(raw: unknown): ApiPackageDecision {
 const record = asRecord(raw, 'package decision');
 const decisionType = requireString(record, 'decisionType', 'package decision');
 if (!DECISION_TYPES.includes(decisionType)) {
 throw new Error(`package decision has an unknown type ${decisionType}`);
 }
 return {
 id: requireString(record, 'id', 'package decision'),
 tenantId: requireString(record, 'tenantId', 'package decision'),
 packageId: requireString(record, 'packageId', 'package decision'),
 packageTitle: requireString(record, 'packageTitle', 'package decision'),
 packageStatus: requireString(record, 'packageStatus', 'package decision'),
 decisionType: decisionType as PackageDecisionType,
 reason: requireString(record, 'reason', 'package decision'),
 decidedByUserId: requireString(record, 'decidedByUserId', 'package decision'),
 decidedAt: requireString(record, 'decidedAt', 'package decision'),
 submissionVersion: requireNumber(record, 'submissionVersion', 'package decision'),
 };
}

function parseVersion(raw: unknown): ApiSubmissionVersion {
 const record = asRecord(raw, 'submission version');
 if (!Array.isArray(record.evidenceRefs)) {
 throw new Error('submission version is missing evidence references');
 }
 return {
 id: requireString(record, 'id', 'submission version'),
 tenantId: requireString(record, 'tenantId', 'submission version'),
 packageId: requireString(record, 'packageId', 'submission version'),
 submissionVersion: requireNumber(record, 'submissionVersion', 'submission version'),
 title: requireString(record, 'title', 'submission version'),
 description: nullableString(record, 'description', 'submission version'),
 ownerUserId: requireString(record, 'ownerUserId', 'submission version'),
 reviewerUserId: nullableString(record, 'reviewerUserId', 'submission version'),
 proposedDisposition: parseDisposition(record, 'submission version', true) as ProposedDisposition,
 summary: requireString(record, 'summary', 'submission version'),
 observations: requireString(record, 'observations', 'submission version'),
 limitationsAcknowledged: requireBoolean(record, 'limitationsAcknowledged', 'submission version'),
 nextSteps: requireString(record, 'nextSteps', 'submission version'),
 rationale: requireString(record, 'rationale', 'submission version'),
 evidenceRefs: record.evidenceRefs as ApiSubmissionVersion['evidenceRefs'],
 submittedByUserId: requireString(record, 'submittedByUserId', 'submission version'),
 submittedAt: requireString(record, 'submittedAt', 'submission version'),
 };
}

export function parseDetail(raw: unknown): ApiPackageDetail {
 const record = asRecord(raw, 'decision package detail');
 if (!Array.isArray(record.evidence) || !Array.isArray(record.decisions)
 || !Array.isArray(record.versions)) {
 throw new Error('decision package detail is missing evidence, decisions, or versions');
 }
 return {
 decisionPackage: parsePackage(record.decisionPackage),
 evidence: record.evidence.map(parseEvidence),
 decisions: record.decisions.map(parseDecision),
 versions: record.versions.map(parseVersion),
 };
}

export function parsePage(raw: unknown): ApiPackagePage {
 const record = asRecord(raw, 'decision package page');
 if (!Array.isArray(record.items)) throw new Error('decision package page is missing items');
 return {
 items: record.items.map(parseSummary),
 total: requireNumber(record, 'total', 'decision package page'),
 limit: requireNumber(record, 'limit', 'decision package page'),
 offset: requireNumber(record, 'offset', 'decision package page'),
 };
}

export interface PackagesResult {
 page: ApiPackagePage;
 tenant: TenantContext;
}

export async function loadPackages(
 query: PackageListQuery,
 signal?: AbortSignal,
): Promise<PackagesResult> {
 const tenant = await ensureTenantContext();
 const page = parsePage(await scenarioDecisionsApi.list(query, signal));
 return { page, tenant };
}

export async function loadPackageDetail(
 packageId: string,
 signal?: AbortSignal,
): Promise<{ detail: ApiPackageDetail; tenant: TenantContext }> {
 const tenant = await ensureTenantContext();
 const detail = parseDetail(await scenarioDecisionsApi.detail(packageId, signal));
 if (detail.decisionPackage.id !== packageId) {
 throw new Error('decision package detail does not match the requested package');
 }
 return { detail, tenant };
}

export async function createPackage(body: CreatePackageBody): Promise<ApiPackageDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioDecisionsApi.create(body));
}

export async function updateDraft(
 packageId: string,
 body: UpdateDraftBody,
): Promise<ApiPackageDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioDecisionsApi.updateDraft(packageId, body));
}

export async function linkEvidence(
 packageId: string,
 documentId: string,
): Promise<ApiPackageDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioDecisionsApi.linkEvidence(packageId, documentId));
}

export async function unlinkEvidence(
 packageId: string,
 linkId: string,
): Promise<ApiPackageDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioDecisionsApi.unlinkEvidence(packageId, linkId));
}

export async function submitPackage(
 packageId: string,
 expectedVersion: number,
): Promise<ApiPackageDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioDecisionsApi.submit(packageId, expectedVersion));
}

export async function withdrawPackage(
 packageId: string,
 expectedVersion: number,
 reason: string | null,
): Promise<ApiPackageDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioDecisionsApi.withdraw(packageId, expectedVersion, reason));
}

export async function revisePackage(
 packageId: string,
 expectedVersion: number,
): Promise<ApiPackageDetail> {
 await ensureTenantContext();
 return parseDetail(await scenarioDecisionsApi.revise(packageId, expectedVersion));
}

export async function decidePackage(
 packageId: string,
 expectedVersion: number,
 decisionType: PackageDecisionType,
 reason: string,
): Promise<ApiPackageDetail> {
 await ensureTenantContext();
 return parseDetail(
 await scenarioDecisionsApi.decide(packageId, expectedVersion, decisionType, reason),
 );
}

export async function loadPackageDecisionHistory(
 signal?: AbortSignal,
): Promise<{ decisions: ApiPackageDecision[]; tenant: TenantContext }> {
 const tenant = await ensureTenantContext();
 const raw = await scenarioDecisionsApi.decisionHistory(100, 0, signal);
 if (!Array.isArray(raw)) throw new Error('package decision history is not a list');
 return { decisions: raw.map(parseDecision), tenant };
}

/** User-facing message for any API failure (the backend's messages are accurate). */
export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}

export function apiErrorStatus(error: unknown): number {
 return normalizeApiError(error).status;
}
