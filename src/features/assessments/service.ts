// src/features/assessments/service.ts
import {
 assessmentsApi,
 ASSESSMENT_STATUSES,
 FINDING_STATUSES,
 FINDING_TYPES,
 SEVERITIES,
 type ApiAssessment,
 type ApiAssessmentStatus,
 type ApiClaim,
 type ApiClaimInput,
 type ApiCompareClaimsResult,
 type ApiCreateFindingResult,
 type ApiEvidencePassage,
 type ApiExtractClaimsResult,
 type ApiFinding,
 type ApiFindingDecision,
 type ApiFindingType,
 type ApiSeverity,
 type CreateFindingPayload,
} from './api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';
import { vendorsApi, type ApiVendor } from '../vendors/api';

/**
 * Adapter seam between the Assessments UI and the real backend.
 *
 * Like the access-grants workspace, there is NO demo fallback here:
 * assessments, claims, and findings come from the tenant's real API
 * records, and a failed load surfaces as a retryable error state.
 * Mutations resolve with the server's returned views; the UI never
 * simulates a transition, a severity, or a decision.
 *
 * Responses are validated fail-closed at this seam: a payload whose
 * enum values or required fields do not match the contract throws a
 * precise error instead of reaching the UI as plausible-looking data.
 * The server remains the authority — validation here only refuses to
 * render what the contract says cannot exist.
 */

export interface AssessmentsResult {
 assessments: ApiAssessment[];
 tenant: TenantContext;
}

function isRecord(value: unknown): value is Record<string, unknown> {
 return typeof value === 'object' && value !== null;
}

function requireString(value: unknown, field: string): string {
 if (typeof value !== 'string' || value.length === 0) {
 throw new Error(`Invalid assessment response: ${field} is missing or not a string`);
 }
 return value;
}

/**
 * A required-but-nullable contract field: an explicit null is a legal
 * value, but a MISSING field is a contract violation and must fail —
 * the two are never conflated.
 */
function nullableString(value: unknown, field: string): string | null {
 if (value === undefined) {
 throw new Error(`Invalid assessment response: ${field} is missing`);
 }
 if (value === null) return null;
 if (typeof value !== 'string') {
 throw new Error(`Invalid assessment response: ${field} is not a string`);
 }
 return value;
}

/** A string field that may legitimately be empty in one exact case
 *  (see parseCompareClaimsResult's zero-result rule). */
function requireStringAllowEmpty(value: unknown, field: string): string {
 if (typeof value !== 'string') {
 throw new Error(`Invalid assessment response: ${field} is missing or not a string`);
 }
 return value;
}

function requireInt(value: unknown, field: string): number {
 if (typeof value !== 'number' || !Number.isInteger(value)) {
 throw new Error(`Invalid assessment response: ${field} is missing or not an integer`);
 }
 return value;
}

/** A required-but-nullable integer field (e.g. a finding's evidence
 *  page number): explicit null is legal, missing fails, and a
 *  non-integer number fails. */
function nullableInt(value: unknown, field: string): number | null {
 if (value === undefined) {
 throw new Error(`Invalid assessment response: ${field} is missing`);
 }
 if (value === null) return null;
 return requireInt(value, field);
}

function requireEnum<T extends string>(value: unknown, allowed: readonly T[], field: string): T {
 if (typeof value === 'string' && (allowed as readonly string[]).includes(value)) {
 return value as T;
 }
 throw new Error(`Invalid assessment response: ${field} has an unknown value`);
}

/** Validate one assessment view against the contract (fail-closed). */
export function parseAssessment(value: unknown): ApiAssessment {
 if (!isRecord(value)) throw new Error('Invalid assessment response: not an object');
 return {
 id: requireString(value.id, 'assessment.id'),
 tenantId: requireString(value.tenantId, 'assessment.tenantId'),
 vendorId: requireString(value.vendorId, 'assessment.vendorId'),
 status: requireEnum(value.status, ASSESSMENT_STATUSES, 'assessment.status'),
 createdByUserId: requireString(value.createdByUserId, 'assessment.createdByUserId'),
 createdAt: requireString(value.createdAt, 'assessment.createdAt'),
 updatedAt: requireString(value.updatedAt, 'assessment.updatedAt'),
 };
}

/** Validate one claim view against the contract (fail-closed). */
export function parseClaim(value: unknown): ApiClaim {
 if (!isRecord(value)) throw new Error('Invalid assessment response: claim is not an object');
 return {
 id: requireString(value.id, 'claim.id'),
 assessmentId: requireString(value.assessmentId, 'claim.assessmentId'),
 questionText: requireString(value.questionText, 'claim.questionText'),
 answerText: requireString(value.answerText, 'claim.answerText'),
 createdAt: requireString(value.createdAt, 'claim.createdAt'),
 };
}

/** Validate one finding view against the contract (fail-closed). */
export function parseFinding(value: unknown): ApiFinding {
 if (!isRecord(value)) throw new Error('Invalid assessment response: finding is not an object');
 return {
 id: requireString(value.id, 'finding.id'),
 tenantId: requireString(value.tenantId, 'finding.tenantId'),
 assessmentId: requireString(value.assessmentId, 'finding.assessmentId'),
 claimId: nullableString(value.claimId, 'finding.claimId'),
 findingType: requireEnum(value.findingType, FINDING_TYPES, 'finding.findingType'),
 severity: requireEnum(value.severity, SEVERITIES, 'finding.severity'),
 title: requireString(value.title, 'finding.title'),
 explanation: requireString(value.explanation, 'finding.explanation'),
 evidenceRecordId: nullableString(value.evidenceRecordId, 'finding.evidenceRecordId'),
 evidencePageNumber: nullableInt(value.evidencePageNumber, 'finding.evidencePageNumber'),
 evidenceQuote: nullableString(value.evidenceQuote, 'finding.evidenceQuote'),
 evidenceQuoteSha256: nullableString(value.evidenceQuoteSha256, 'finding.evidenceQuoteSha256'),
 status: requireEnum(value.status, FINDING_STATUSES, 'finding.status'),
 decidedByUserId: nullableString(value.decidedByUserId, 'finding.decidedByUserId'),
 decidedAt: nullableString(value.decidedAt, 'finding.decidedAt'),
 decisionReason: nullableString(value.decisionReason, 'finding.decisionReason'),
 createdAt: requireString(value.createdAt, 'finding.createdAt'),
 updatedAt: requireString(value.updatedAt, 'finding.updatedAt'),
 };
}

/** Validate an extract result as a COMPLETE object (fail-closed): a
 *  missing claims array is a contract violation, never an empty set. */
export function parseExtractClaimsResult(value: unknown): ApiExtractClaimsResult {
 if (!isRecord(value)) throw new Error('Invalid assessment response: extract result is not an object');
 if (!Array.isArray(value.claims)) {
 throw new Error('Invalid assessment response: extract result claims are missing or not an array');
 }
 const claims = value.claims.map(parseClaim);
 const claimCount = requireInt(value.claimCount, 'extract.claimCount');
 if (claimCount !== claims.length) {
 throw new Error('Invalid assessment response: extract.claimCount does not match the claims array length');
 }
 return {
 assessmentId: requireString(value.assessmentId, 'extract.assessmentId'),
 claimCount,
 claims,
 provider: requireString(value.provider, 'extract.provider'),
 model: requireString(value.model, 'extract.model'),
 };
}

/** Validate a compare result as a COMPLETE object (fail-closed): a
 *  missing findings array is a contract violation, never an empty set. */
export function parseCompareClaimsResult(value: unknown): ApiCompareClaimsResult {
 if (!isRecord(value)) throw new Error('Invalid assessment response: compare result is not an object');
 if (!Array.isArray(value.findings)) {
 throw new Error('Invalid assessment response: compare result findings are missing or not an array');
 }
 const findings = value.findings.map(parseFinding);
 const findingCount = requireInt(value.findingCount, 'compare.findingCount');
 if (findingCount !== findings.length) {
 throw new Error('Invalid assessment response: compare.findingCount does not match the findings array length');
 }
 // The backend's legitimate zero-claims response (no claims to
 // compare, so no model was ever called) is findingCount 0, an empty
 // findings array, and EMPTY provider/model strings. Empty
 // provider/model are permitted for that exact case only — whenever
 // findings exist, both must be non-empty.
 const zeroResult = findingCount === 0 && findings.length === 0;
 return {
 assessmentId: requireString(value.assessmentId, 'compare.assessmentId'),
 findingCount,
 findings,
 provider: zeroResult
 ? requireStringAllowEmpty(value.provider, 'compare.provider')
 : requireString(value.provider, 'compare.provider'),
 model: zeroResult
 ? requireStringAllowEmpty(value.model, 'compare.model')
 : requireString(value.model, 'compare.model'),
 };
}

/** Validate a create-finding result as an object before any of its
 *  properties are read (fail-closed). */
export function parseCreateFindingResult(value: unknown): ApiCreateFindingResult {
 if (!isRecord(value)) throw new Error('Invalid assessment response: create-finding result is not an object');
 return {
 findingId: requireString(value.findingId, 'createFinding.findingId'),
 status: requireEnum(value.status, FINDING_STATUSES, 'createFinding.status'),
 findingType: requireEnum(value.findingType, FINDING_TYPES, 'createFinding.findingType'),
 severity: requireEnum(value.severity, SEVERITIES, 'createFinding.severity'),
 };
}

/**
 * The server's deterministic severity rule (AssessmentData), mirrored
 * for presentation only — e.g. previewing what a finding type will
 * carry. The severity on every stored finding is computed by the
 * server; this function never decides one.
 */
export function severityForFindingType(type: ApiFindingType): ApiSeverity {
 switch (type) {
 case 'Contradictory': return 'Critical';
 case 'Unsupported': return 'High';
 case 'Missing': return 'Medium';
 case 'Supported': return 'Low';
 }
}

/** Load the tenant's assessments, optionally filtered to one vendor. */
export async function loadAssessments(
 vendorId?: string,
 signal?: AbortSignal,
): Promise<AssessmentsResult> {
 const tenant = await ensureTenantContext(signal);
 const raw = await assessmentsApi.list(vendorId, signal);
 if (!Array.isArray(raw)) throw new Error('Invalid assessment response: list is not an array');
 return { assessments: raw.map(parseAssessment), tenant };
}

/** The tenant's real vendor records, for name resolution and the
 *  launch picker. Names are never invented: a vendor id that is not
 *  in this directory renders as a short-id fallback in the UI. */
export async function loadAssessmentVendors(signal?: AbortSignal): Promise<ApiVendor[]> {
 await ensureTenantContext(signal);
 return vendorsApi.list(signal);
}

/** Load one assessment by id. */
export async function loadAssessment(id: string, signal?: AbortSignal): Promise<ApiAssessment> {
 await ensureTenantContext(signal);
 return parseAssessment(await assessmentsApi.getById(id, signal));
}

/** Load an assessment's claim set. */
export async function loadAssessmentClaims(id: string, signal?: AbortSignal): Promise<ApiClaim[]> {
 await ensureTenantContext(signal);
 const raw = await assessmentsApi.listClaims(id, signal);
 if (!Array.isArray(raw)) throw new Error('Invalid assessment response: claims are not an array');
 return raw.map(parseClaim);
}

/** Load an assessment's findings. */
export async function loadAssessmentFindings(id: string, signal?: AbortSignal): Promise<ApiFinding[]> {
 await ensureTenantContext(signal);
 const raw = await assessmentsApi.listFindings(id, signal);
 if (!Array.isArray(raw)) throw new Error('Invalid assessment response: findings are not an array');
 return raw.map(parseFinding);
}

/** Create a Draft assessment for a vendor. Resolves with the server's view. */
export async function createAssessment(vendorId: string): Promise<ApiAssessment> {
 await ensureTenantContext();
 return parseAssessment(await assessmentsApi.create({ vendorId }));
}

/** Move an assessment through its lifecycle. The server enforces the
 *  legal transitions; resolves with the server's updated view. */
export async function setAssessmentStatus(
 id: string,
 status: ApiAssessmentStatus,
): Promise<ApiAssessment> {
 await ensureTenantContext();
 return parseAssessment(await assessmentsApi.setStatus(id, status));
}

/** Replace the whole claim set by hand (no model involved). */
export async function replaceAssessmentClaims(
 id: string,
 claims: ApiClaimInput[],
): Promise<ApiClaim[]> {
 await ensureTenantContext();
 const raw = await assessmentsApi.replaceClaims(id, claims);
 if (!Array.isArray(raw)) throw new Error('Invalid assessment response: claims are not an array');
 return raw.map(parseClaim);
}

/** Model-driven claim extraction. Fails closed (server error) when no
 *  model provider is configured — never a fabricated claim set. */
export async function extractAssessmentClaims(
 id: string,
 claims: ApiClaimInput[],
): Promise<ApiExtractClaimsResult> {
 await ensureTenantContext();
 return parseExtractClaimsResult(await assessmentsApi.extractClaims(id, claims));
}

/** Model-driven comparison against document passages (references
 *  only). Every returned finding is validated before it is handed on. */
export async function compareAssessmentClaims(
 id: string,
 passages: ApiEvidencePassage[],
): Promise<ApiCompareClaimsResult> {
 await ensureTenantContext();
 return parseCompareClaimsResult(await assessmentsApi.compareClaims(id, passages));
}

/** Create a finding as Pending Approval. Resolves with the server's
 *  result, including its deterministically computed severity. */
export async function createAssessmentFinding(
 id: string,
 payload: CreateFindingPayload,
): Promise<ApiCreateFindingResult> {
 await ensureTenantContext();
 return parseCreateFindingResult(await assessmentsApi.createFinding(id, payload));
}

/** Record the human decision on a finding — the only path to Approved
 *  or Rejected. Resolves with the server's updated finding. */
export async function decideAssessmentFinding(
 id: string,
 findingId: string,
 decision: ApiFindingDecision,
 reason?: string | null,
): Promise<ApiFinding> {
 await ensureTenantContext();
 return parseFinding(await assessmentsApi.decideFinding(id, findingId, { decision, reason }));
}

/** User-facing message for any API failure (the backend's messages are accurate). */
export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}
