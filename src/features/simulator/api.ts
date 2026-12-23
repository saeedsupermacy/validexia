// src/features/simulator/api.ts
import { api } from '../../shared/api/client';

/**
 * Real backend contract — mirrors the Risk Flight Simulator endpoints
 * (backend, /api/v1/risk-simulator) field for field (M3.10).
 *
 * The simulator is hypothetical only: a preview is computed in memory
 * from confirmed, active records and is never saved, applied or audited.
 * There is no endpoint here that changes a record — the only POST is the
 * preview computation itself. Results are counts, distributions and
 * per-record before/after states with traceable paths; no probability,
 * loss, prediction or score exists anywhere in this contract.
 */

export interface ApiScenarioType {
 type: string;
 label: string;
 description: string;
 /** Kind of record the scenario targets (e.g. vendor, fourth party, grant, arrangement). */
 targetType: string;
 requiresMateriality: boolean;
 /** Allowed new-materiality values; non-empty only when requiresMateriality. */
 materialityOptions: string[];
}

export interface ApiSimulatorTarget {
 id: string;
 name: string;
 detail: string | null;
}

export interface ApiSimulatorTargets {
 scenarioType: string;
 targets: ApiSimulatorTarget[];
 totalTargets: number;
 /** True when more eligible targets exist than were returned — never silent. */
 truncated: boolean;
}

export interface ApiPreviewRequest {
 scenarioType: string;
 targetId: string;
 newMateriality: string | null;
}

export interface ApiSimulatorCounts {
 vendors: number;
 arrangements: number;
 fourthParties: number;
 eligibleRelationships: number;
 eligibleAssociations: number;
 activeConfirmedGrants: number;
 systemsWithRecordedAccess: number;
}

export interface ApiSimulatorEffect {
 recordType: string;
 recordId: string;
 recordName: string;
 before: string;
 after: string;
 explanation: string;
 /** Traceable recorded path from the scenario target to this record. */
 path: string;
}

export interface ApiBeforeAfterCount {
 label: string;
 before: number;
 after: number;
}

export interface ApiMaterialityDistributionEntry {
 materiality: string;
 arrangements: number;
}

export interface ApiSimulatorExcluded {
 unverifiedRelationships: number;
 terminalRelationships: number;
 unverifiedAssociations: number;
 terminalAssociations: number;
 associationsExcludedForParent: number;
 grantsNotActiveOrUnconfirmed: number;
 legacyDependentSystemNames: number;
 notes: string[];
}

export interface ApiSimulatorPreview {
 scenarioType: string;
 targetId: string;
 targetName: string;
 hypotheticalStatement: string;
 generatedAt: string;
 assumptions: string[];
 startingCounts: ApiSimulatorCounts;
 directEffects: ApiSimulatorEffect[];
 downstreamEffects: ApiSimulatorEffect[];
 unchangedCounts: ApiSimulatorCounts;
 beforeAfterCounts: ApiBeforeAfterCount[];
 materialityDistributionBefore: ApiMaterialityDistributionEntry[];
 materialityDistributionAfter: ApiMaterialityDistributionEntry[];
 excluded: ApiSimulatorExcluded;
 completeness: {
 complete: boolean;
 limitations: string[];
 };
}

/**
 * Scenario comparison contract (M3.17) — mirrors POST /risk-simulator/compare.
 * 2–4 scenarios are computed by the backend engine over one shared snapshot;
 * impacts match by stable (category, recordId) only. A refused scenario is
 * reported inside the comparison as REFUSED / NOT_EVALUATED, never as zero.
 * No overall score, ranking, probability or loss exists in this contract.
 */
export interface ApiCompareRequest {
 scenarios: ApiPreviewRequest[];
}

export interface ApiCategoryCount {
 category: string;
 distinctRecords: number;
 directRecords: number;
 downstreamRecords: number;
}

export interface ApiScenarioResult {
 scenarioId: string;
 name: string;
 scenarioType: string;
 targetId: string;
 targetName: string | null;
 newMateriality: string | null;
 status: string;
 refusal: { code: string; message: string } | null;
 affectedCountsByCategory: ApiCategoryCount[];
 totalAffectedRecords: number | null;
 result: ApiSimulatorPreview | null;
 completeness: { complete: boolean; limitations: string[] } | null;
 limitations: string[];
 sourceRefs: string[];
}

export interface ApiImpactEffectRef {
 direct: boolean;
 before: string;
 after: string;
 explanation: string;
 path: string;
}

export interface ApiImpactMembership {
 scenarioId: string;
 /** PRESENT | NOT_AFFECTED | NOT_EVALUATED */
 state: string;
 effects: ApiImpactEffectRef[];
}

export interface ApiComparisonImpact {
 category: string;
 recordId: string;
 label: string;
 presentInScenarioIds: string[];
 membership: ApiImpactMembership[];
 sourceRefs: string[];
}

export interface ApiQuantitativeValue {
 scenarioId: string;
 /** VALUE | NOT_EVALUATED */
 state: string;
 value: number | null;
 changeFromStarting: number | null;
}

export interface ApiQuantitativeDifference {
 metric: string;
 definition: string;
 unit: string;
 comparable: boolean;
 values: ApiQuantitativeValue[];
 note: string;
}

export interface ApiScenarioComparison {
 comparisonId: string;
 generatedAt: string;
 notice: string;
 scenarioResults: ApiScenarioResult[];
 shared: ApiComparisonImpact[];
 scenarioSpecific: ApiComparisonImpact[];
 quantitativeDifferences: ApiQuantitativeDifference[];
 sourceConsistency: {
 sharedSnapshot: boolean;
 snapshotRecords: number;
 description: string;
 };
 completeness: {
 complete: boolean;
 refusedScenarioIds: string[];
 incompleteScenarioIds: string[];
 limitations: string[];
 };
 limitations: string[];
}

export const simulatorApi = {
 scenarioTypes: (signal?: AbortSignal) =>
 api.get<ApiScenarioType[]>('/risk-simulator/scenario-types', { signal }),

 targets: (scenarioType: string, signal?: AbortSignal) =>
 api.get<ApiSimulatorTargets>('/risk-simulator/targets', {
 params: { scenarioType },
 signal,
 }),

 preview: (request: ApiPreviewRequest, signal?: AbortSignal) =>
 api.post<ApiSimulatorPreview>('/risk-simulator/preview', request, { signal }),

 compare: (request: ApiCompareRequest, signal?: AbortSignal) =>
 api.post<ApiScenarioComparison>('/risk-simulator/compare', request, { signal }),
};
