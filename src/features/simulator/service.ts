// src/features/simulator/service.ts
import {
 simulatorApi,
 type ApiBeforeAfterCount,
 type ApiCategoryCount,
 type ApiComparisonImpact,
 type ApiCompareRequest,
 type ApiImpactEffectRef,
 type ApiQuantitativeDifference,
 type ApiScenarioComparison,
 type ApiScenarioResult,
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

function nullableCount(record: Record<string, unknown>, field: string, what: string): number | null {
 const value = record[field];
 if (value === null) return null;
 if (typeof value === 'number' && Number.isFinite(value) && value >= 0) return value;
 throw new Error(`${what} has an invalid ${field}`);
}

function nullableSigned(record: Record<string, unknown>, field: string, what: string): number | null {
 const value = record[field];
 if (value === null) return null;
 if (typeof value === 'number' && Number.isFinite(value)) return value;
 throw new Error(`${what} has an invalid ${field}`);
}

function parseCategoryCount(raw: unknown): ApiCategoryCount {
 const record = asRecord(raw, 'category count');
 return {
 category: requireString(record, 'category', 'category count'),
 distinctRecords: requireCount(record, 'distinctRecords', 'category count'),
 directRecords: requireCount(record, 'directRecords', 'category count'),
 downstreamRecords: requireCount(record, 'downstreamRecords', 'category count'),
 };
}

function parseScenarioResult(raw: unknown, request: ApiPreviewRequest): ApiScenarioResult {
 const record = asRecord(raw, 'scenario result');
 const scenarioType = requireString(record, 'scenarioType', 'scenario result');
 const targetId = requireString(record, 'targetId', 'scenario result');
 if (scenarioType !== request.scenarioType || targetId !== request.targetId) {
 throw new Error('comparison scenario result does not match the requested scenario and target');
 }
 const status = requireString(record, 'status', 'scenario result');
 if (status !== 'COMPLETED' && status !== 'REFUSED') {
 throw new Error('scenario result has an unknown status');
 }
 if (!Array.isArray(record.affectedCountsByCategory)) {
 throw new Error('scenario result is missing affected counts');
 }
 let refusal: ApiScenarioResult['refusal'] = null;
 if (record.refusal !== null) {
 const refusalRecord = asRecord(record.refusal, 'scenario refusal');
 refusal = {
 code: requireString(refusalRecord, 'code', 'scenario refusal'),
 message: requireString(refusalRecord, 'message', 'scenario refusal'),
 };
 }
 let completeness: ApiScenarioResult['completeness'] = null;
 if (record.completeness !== null) {
 const completenessRecord = asRecord(record.completeness, 'scenario completeness');
 completeness = {
 complete: requireBoolean(completenessRecord, 'complete', 'scenario completeness'),
 limitations: stringList(completenessRecord.limitations, 'scenario completeness limitations'),
 };
 }
 // A refused scenario must carry a refusal and no result; a completed one the reverse.
 if (status === 'REFUSED' && (refusal === null || record.result !== null)) {
 throw new Error('refused scenario result is malformed');
 }
 if (status === 'COMPLETED' && (refusal !== null || record.result === null)) {
 throw new Error('completed scenario result is malformed');
 }
 return {
 scenarioId: requireString(record, 'scenarioId', 'scenario result'),
 name: requireString(record, 'name', 'scenario result'),
 scenarioType,
 targetId,
 targetName: nullableString(record, 'targetName', 'scenario result'),
 newMateriality: nullableString(record, 'newMateriality', 'scenario result'),
 status,
 refusal,
 affectedCountsByCategory: record.affectedCountsByCategory.map(parseCategoryCount),
 totalAffectedRecords: nullableCount(record, 'totalAffectedRecords', 'scenario result'),
 result: record.result === null ? null : parsePreview(record.result, request),
 completeness,
 limitations: stringList(record.limitations, 'scenario limitations'),
 sourceRefs: stringList(record.sourceRefs, 'scenario source refs'),
 };
}

function parseImpactEffectRef(raw: unknown): ApiImpactEffectRef {
 const record = asRecord(raw, 'impact effect');
 return {
 direct: requireBoolean(record, 'direct', 'impact effect'),
 before: stateString(record, 'before', 'impact effect'),
 after: stateString(record, 'after', 'impact effect'),
 explanation: requireString(record, 'explanation', 'impact effect'),
 path: stateString(record, 'path', 'impact effect'),
 };
}

function parseImpact(raw: unknown, scenarioIds: string[]): ApiComparisonImpact {
 const record = asRecord(raw, 'comparison impact');
 if (!Array.isArray(record.membership) || record.membership.length !== scenarioIds.length) {
 throw new Error('comparison impact membership does not cover every scenario');
 }
 const membership = record.membership.map(entry => {
 const membershipRecord = asRecord(entry, 'impact membership');
 const state = requireString(membershipRecord, 'state', 'impact membership');
 if (state !== 'PRESENT' && state !== 'NOT_AFFECTED' && state !== 'NOT_EVALUATED') {
 throw new Error('impact membership has an unknown state');
 }
 if (!Array.isArray(membershipRecord.effects)) {
 throw new Error('impact membership is missing effects');
 }
 return {
 scenarioId: requireString(membershipRecord, 'scenarioId', 'impact membership'),
 state,
 effects: membershipRecord.effects.map(parseImpactEffectRef),
 };
 });
 if (membership.some((entry, index) => entry.scenarioId !== scenarioIds[index])) {
 throw new Error('comparison impact membership is out of order');
 }
 return {
 category: requireString(record, 'category', 'comparison impact'),
 recordId: requireString(record, 'recordId', 'comparison impact'),
 label: requireString(record, 'label', 'comparison impact'),
 presentInScenarioIds: stringList(record.presentInScenarioIds, 'impact present-in list'),
 membership,
 sourceRefs: stringList(record.sourceRefs, 'impact source refs'),
 };
}

function parseQuantitativeDifference(
 raw: unknown,
 scenarioIds: string[],
): ApiQuantitativeDifference {
 const record = asRecord(raw, 'quantitative difference');
 if (!Array.isArray(record.values) || record.values.length !== scenarioIds.length) {
 throw new Error('quantitative difference does not cover every scenario');
 }
 const values = record.values.map(entry => {
 const valueRecord = asRecord(entry, 'quantitative value');
 const state = requireString(valueRecord, 'state', 'quantitative value');
 if (state !== 'VALUE' && state !== 'NOT_EVALUATED') {
 throw new Error('quantitative value has an unknown state');
 }
 const value = nullableCount(valueRecord, 'value', 'quantitative value');
 // Missing is never zero: VALUE carries a number (possibly explicit 0),
 // NOT_EVALUATED carries none.
 if ((state === 'VALUE') !== (value !== null)) {
 throw new Error('quantitative value state does not match its value');
 }
 return {
 scenarioId: requireString(valueRecord, 'scenarioId', 'quantitative value'),
 state,
 value,
 changeFromStarting: nullableSigned(valueRecord, 'changeFromStarting', 'quantitative value'),
 };
 });
 if (values.some((entry, index) => entry.scenarioId !== scenarioIds[index])) {
 throw new Error('quantitative difference values are out of order');
 }
 return {
 metric: requireString(record, 'metric', 'quantitative difference'),
 definition: requireString(record, 'definition', 'quantitative difference'),
 unit: requireString(record, 'unit', 'quantitative difference'),
 comparable: requireBoolean(record, 'comparable', 'quantitative difference'),
 values,
 note: requireString(record, 'note', 'quantitative difference'),
 };
}

export function parseComparison(
 raw: unknown,
 request: ApiCompareRequest,
): ApiScenarioComparison {
 const record = asRecord(raw, 'scenario comparison');
 if (!Array.isArray(record.scenarioResults)
 || record.scenarioResults.length !== request.scenarios.length
 || !Array.isArray(record.shared)
 || !Array.isArray(record.scenarioSpecific)
 || !Array.isArray(record.quantitativeDifferences)) {
 throw new Error('scenario comparison is missing scenario, impact or metric lists');
 }
 const scenarioResults = record.scenarioResults.map(
 (entry, index) => parseScenarioResult(entry, request.scenarios[index]),
 );
 const scenarioIds = scenarioResults.map(result => result.scenarioId);
 requireUnique(scenarioIds, 'comparison scenario ids');
 const consistencyRecord = asRecord(record.sourceConsistency, 'source consistency');
 const completenessRecord = asRecord(record.completeness, 'comparison completeness');
 return {
 comparisonId: requireString(record, 'comparisonId', 'scenario comparison'),
 generatedAt: requireString(record, 'generatedAt', 'scenario comparison'),
 notice: requireString(record, 'notice', 'scenario comparison'),
 scenarioResults,
 shared: record.shared.map(entry => parseImpact(entry, scenarioIds)),
 scenarioSpecific: record.scenarioSpecific.map(entry => parseImpact(entry, scenarioIds)),
 quantitativeDifferences: record.quantitativeDifferences.map(
 entry => parseQuantitativeDifference(entry, scenarioIds),
 ),
 sourceConsistency: {
 sharedSnapshot: requireBoolean(consistencyRecord, 'sharedSnapshot', 'source consistency'),
 snapshotRecords: requireCount(consistencyRecord, 'snapshotRecords', 'source consistency'),
 description: requireString(consistencyRecord, 'description', 'source consistency'),
 },
 completeness: {
 complete: requireBoolean(completenessRecord, 'complete', 'comparison completeness'),
 refusedScenarioIds: stringList(completenessRecord.refusedScenarioIds, 'refused scenario ids'),
 incompleteScenarioIds: stringList(
 completenessRecord.incompleteScenarioIds, 'incomplete scenario ids',
 ),
 limitations: stringList(completenessRecord.limitations, 'comparison completeness limitations'),
 },
 limitations: stringList(record.limitations, 'comparison limitations'),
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

export async function runComparison(
 request: ApiCompareRequest,
 signal?: AbortSignal,
): Promise<ApiScenarioComparison> {
 await ensureTenantContext();
 return parseComparison(await simulatorApi.compare(request, signal), request);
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
