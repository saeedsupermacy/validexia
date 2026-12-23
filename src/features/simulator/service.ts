// src/features/simulator/service.ts
import {
 simulatorApi,
 type ApiBeforeAfterCount,
 type ApiMaterialityDistributionEntry,
 type ApiPreviewRequest,
 type ApiScenarioType,
 type ApiSimulatorCounts,
 type ApiSimulatorEffect,
 type ApiSimulatorExcluded,
 type ApiSimulatorPreview,
 type ApiSimulatorTarget,
 type ApiSimulatorTargets,
} from './api';
import { ensureTenantContext, type TenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';

/**
 * Adapter seam between the Risk Simulator UI and the real backend. Like
 * dependency intelligence there is no demo data and no fallback: a failed
 * load surfaces as a retryable error state, and every server payload is
 * validated before the UI renders it — a malformed payload fails honestly
 * instead of rendering as a preview. A preview whose scenario or target
 * does not echo the request is rejected outright, so a stale or crossed
 * response can never be shown as the answer to the current inputs.
 */

const COUNT_FIELDS = [
 'vendors', 'arrangements', 'fourthParties', 'eligibleRelationships',
 'eligibleAssociations', 'activeConfirmedGrants', 'systemsWithRecordedAccess',
] as const;

const EXCLUDED_COUNT_FIELDS = [
 'unverifiedRelationships', 'terminalRelationships', 'unverifiedAssociations', 'terminalAssociations',
 'associationsExcludedForParent', 'grantsNotActiveOrUnconfirmed',
 'legacyDependentSystemNames',
] as const;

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

/** A state label that may legitimately be empty (rendered as such, never invented). */
function stateString(record: Record<string, unknown>, field: string, what: string): string {
 const value = record[field];
 if (typeof value !== 'string') throw new Error(`${what} has an invalid ${field}`);
 return value;
}

function nullableString(record: Record<string, unknown>, field: string, what: string): string | null {
 const value = record[field];
 if (value === null) return null;
 if (typeof value === 'string') return value;
 throw new Error(`${what} has an invalid ${field}`);
}

function requireBoolean(record: Record<string, unknown>, field: string, what: string): boolean {
 const value = record[field];
 if (typeof value !== 'boolean') throw new Error(`${what} has an invalid ${field}`);
 return value;
}

function requireCount(record: Record<string, unknown>, field: string, what: string): number {
 const value = record[field];
 if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) {
 throw new Error(`${what} has an invalid ${field}`);
 }
 return value;
}

function stringList(raw: unknown, what: string): string[] {
 if (!Array.isArray(raw) || raw.some(item => typeof item !== 'string')) {
 throw new Error(`${what} is not a list of strings`);
 }
 return raw as string[];
}

function requireUnique(values: string[], what: string): void {
 if (new Set(values).size !== values.length) {
 throw new Error(`${what} contains duplicates`);
 }
}

export function parseScenarioType(raw: unknown): ApiScenarioType {
 const record = asRecord(raw, 'scenario type');
 const requiresMateriality = requireBoolean(record, 'requiresMateriality', 'scenario type');
 const materialityOptions = stringList(record.materialityOptions, 'materialityOptions');
 if (materialityOptions.some(option => option.length === 0)) {
 throw new Error('scenario type has an empty materiality option');
 }
 requireUnique(materialityOptions, 'materialityOptions');
 if (requiresMateriality && materialityOptions.length === 0) {
 throw new Error('scenario type requires a materiality but offers no options');
 }
 return {
 type: requireString(record, 'type', 'scenario type'),
 label: requireString(record, 'label', 'scenario type'),
 description: requireString(record, 'description', 'scenario type'),
 targetType: requireString(record, 'targetType', 'scenario type'),
 requiresMateriality,
 materialityOptions,
 };
}

export function parseScenarioTypes(raw: unknown): ApiScenarioType[] {
 if (!Array.isArray(raw)) throw new Error('scenario types is not a list');
 const scenarioTypes = raw.map(parseScenarioType);
 requireUnique(scenarioTypes.map(scenario => scenario.type), 'scenario types');
 return scenarioTypes;
}

export function parseTarget(raw: unknown): ApiSimulatorTarget {
 const record = asRecord(raw, 'simulator target');
 return {
 id: requireString(record, 'id', 'simulator target'),
 name: requireString(record, 'name', 'simulator target'),
 detail: nullableString(record, 'detail', 'simulator target'),
 };
}

export function parseTargets(raw: unknown, scenarioType: string): ApiSimulatorTargets {
 const record = asRecord(raw, 'simulator targets');
 const echoedType = requireString(record, 'scenarioType', 'simulator targets');
 if (echoedType !== scenarioType) {
 throw new Error('simulator targets do not match the requested scenario');
 }
 if (!Array.isArray(record.targets)) {
 throw new Error('simulator targets list is not a list');
 }
 const targets = record.targets.map(parseTarget);
 requireUnique(targets.map(target => target.id), 'simulator targets');
 const totalTargets = requireCount(record, 'totalTargets', 'simulator targets');
 if (totalTargets < targets.length) {
 throw new Error('simulator targets total is smaller than the returned list');
 }
 const truncated = requireBoolean(record, 'truncated', 'simulator targets');
 if (!truncated && totalTargets !== targets.length) {
 throw new Error('simulator targets claim completeness but omit eligible targets');
 }
 return { scenarioType: echoedType, targets, totalTargets, truncated };
}

function parseCounts(raw: unknown, what: string): ApiSimulatorCounts {
 const record = asRecord(raw, what);
 return Object.fromEntries(
 COUNT_FIELDS.map(field => [field, requireCount(record, field, what)]),
 ) as unknown as ApiSimulatorCounts;
}

export function parseEffect(raw: unknown): ApiSimulatorEffect {
 const record = asRecord(raw, 'simulator effect');
 return {
 recordType: requireString(record, 'recordType', 'simulator effect'),
 recordId: requireString(record, 'recordId', 'simulator effect'),
 recordName: requireString(record, 'recordName', 'simulator effect'),
 before: stateString(record, 'before', 'simulator effect'),
 after: stateString(record, 'after', 'simulator effect'),
 explanation: requireString(record, 'explanation', 'simulator effect'),
 path: stateString(record, 'path', 'simulator effect'),
 };
}

function parseBeforeAfterCount(raw: unknown): ApiBeforeAfterCount {
 const record = asRecord(raw, 'before/after count');
 return {
 label: requireString(record, 'label', 'before/after count'),
 before: requireCount(record, 'before', 'before/after count'),
 after: requireCount(record, 'after', 'before/after count'),
 };
}

function parseDistributionEntry(raw: unknown): ApiMaterialityDistributionEntry {
 const record = asRecord(raw, 'materiality distribution entry');
 return {
 materiality: requireString(record, 'materiality', 'materiality distribution entry'),
 arrangements: requireCount(record, 'arrangements', 'materiality distribution entry'),
 };
}

function parseDistribution(raw: unknown, what: string): ApiMaterialityDistributionEntry[] {
 if (!Array.isArray(raw)) throw new Error(`${what} is not a list`);
 const entries = raw.map(parseDistributionEntry);
 requireUnique(entries.map(entry => entry.materiality), what);
 return entries;
}

function parseExcluded(raw: unknown): ApiSimulatorExcluded {
 const record = asRecord(raw, 'excluded records');
 const counts = Object.fromEntries(
 EXCLUDED_COUNT_FIELDS.map(field => [field, requireCount(record, field, 'excluded records')]),
 ) as unknown as Omit<ApiSimulatorExcluded, 'notes'>;
 return { ...counts, notes: stringList(record.notes, 'excluded record notes') };
}

export function parsePreview(raw: unknown, request: ApiPreviewRequest): ApiSimulatorPreview {
 const record = asRecord(raw, 'simulator preview');
 const scenarioType = requireString(record, 'scenarioType', 'simulator preview');
 const targetId = requireString(record, 'targetId', 'simulator preview');
 if (scenarioType !== request.scenarioType || targetId !== request.targetId) {
 throw new Error('simulator preview does not match the requested scenario and target');
 }
 if (!Array.isArray(record.directEffects) || !Array.isArray(record.downstreamEffects)
 || !Array.isArray(record.beforeAfterCounts)) {
 throw new Error('simulator preview is missing effect or count lists');
 }
 const completenessRecord = asRecord(record.completeness, 'preview completeness');
 return {
 scenarioType,
 targetId,
 targetName: requireString(record, 'targetName', 'simulator preview'),
 hypotheticalStatement: requireString(record, 'hypotheticalStatement', 'simulator preview'),
 generatedAt: requireString(record, 'generatedAt', 'simulator preview'),
 assumptions: stringList(record.assumptions, 'preview assumptions'),
 startingCounts: parseCounts(record.startingCounts, 'starting counts'),
 directEffects: record.directEffects.map(parseEffect),
 downstreamEffects: record.downstreamEffects.map(parseEffect),
 unchangedCounts: parseCounts(record.unchangedCounts, 'unchanged counts'),
 beforeAfterCounts: record.beforeAfterCounts.map(parseBeforeAfterCount),
 materialityDistributionBefore: parseDistribution(
 record.materialityDistributionBefore, 'materiality distribution before',
 ),
 materialityDistributionAfter: parseDistribution(
 record.materialityDistributionAfter, 'materiality distribution after',
 ),
 excluded: parseExcluded(record.excluded),
 completeness: {
 complete: requireBoolean(completenessRecord, 'complete', 'preview completeness'),
 limitations: stringList(completenessRecord.limitations, 'preview limitations'),
 },
 };
}

export interface ScenarioTypesResult {
 scenarioTypes: ApiScenarioType[];
 tenant: TenantContext;
}

export async function loadScenarioTypes(signal?: AbortSignal): Promise<ScenarioTypesResult> {
 // Tenant resolution is shared app-wide; never tie it to this request's
 // abort signal, or a StrictMode remount can inherit an aborted lookup.
 const tenant = await ensureTenantContext();
 const scenarioTypes = parseScenarioTypes(await simulatorApi.scenarioTypes(signal));
 return { scenarioTypes, tenant };
}

export async function loadTargets(
 scenarioType: string,
 signal?: AbortSignal,
): Promise<ApiSimulatorTargets> {
 await ensureTenantContext();
 return parseTargets(await simulatorApi.targets(scenarioType, signal), scenarioType);
}

export async function runPreview(
 request: ApiPreviewRequest,
 signal?: AbortSignal,
): Promise<ApiSimulatorPreview> {
 await ensureTenantContext();
 return parsePreview(await simulatorApi.preview(request, signal), request);
}

/** User-facing message for any API failure (the backend's messages are accurate). */
export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}

/** Backend error code (e.g. TARGET_INELIGIBLE), for state-specific copy. */
export function apiErrorCode(error: unknown): string {
 return normalizeApiError(error).code;
}

export function apiErrorStatus(error: unknown): number {
 return normalizeApiError(error).status;
}
