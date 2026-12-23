// src/features/scenario-decisions/api.ts
import { api } from '../../shared/api/client';
import type {
 ApiCategoryCount,
 ApiComparisonImpact,
 ApiPreviewRequest,
 ApiQuantitativeDifference,
} from '../simulator/api';

/**
 * Real backend contract — mirrors the scenario decision package endpoints
 * (backend, /api/v1/scenario-decision-packages) field for field (M3.18).
 *
 * A package is documented human preparation around a historical comparison
 * snapshot the server recomputed at creation. Creation sends only scenario
 * definitions — there is no snapshot, outcome, status, creator, submitter or
 * decider field anywhere in this contract. Approving a package approves the
 * preparation only; it authorizes no execution.
 */

export type PackageStatus =
 | 'DRAFT' | 'SUBMITTED' | 'CHANGES_REQUESTED' | 'APPROVED' | 'REJECTED' | 'WITHDRAWN';

export type ProposedDisposition =
 | 'MONITOR' | 'INVESTIGATE' | 'PREPARE_REMEDIATION'
 | 'CONSIDER_RISK_ACCEPTANCE' | 'NO_ACTION_PROPOSED' | 'OTHER';

export type PackageDecisionType =
 | 'APPROVE_PREPARATION' | 'REJECT_PREPARATION' | 'REQUEST_CHANGES';

export interface ApiSnapshotScenario {
 scenarioId: string;
 name: string;
 scenarioType: string;
 targetId: string;
 targetName: string | null;
 newMateriality: string | null;
 /** COMPLETED | REFUSED — refused is preserved, never rendered as zero. */
 status: string;
 refusal: { code: string; message: string } | null;
 affectedCountsByCategory: ApiCategoryCount[];
 totalAffectedRecords: number | null;
 completeness: { complete: boolean; limitations: string[] } | null;
 limitations: string[];
 sourceRefs: string[];
 resultSummary: {
 hypotheticalStatement: string;
 assumptions: string[];
 directEffectCount: number;
 downstreamEffectCount: number;
 boundsNote: string;
 } | null;
}

export interface ApiSnapshotImpact extends ApiComparisonImpact {
 membership: (ApiComparisonImpact['membership'][number] & { effectsOmitted: number })[];
}

/** The bounded historical snapshot captured at package creation. Never live. */
export interface ApiComparisonSnapshot {
 schemaVersion: number;
 kind: string;
 historical: boolean;
 historicalNote: string;
 notice: string;
 comparisonId: string;
 generatedAt: string;
 scenarios: ApiSnapshotScenario[];
 shared: ApiSnapshotImpact[];
 scenarioSpecific: ApiSnapshotImpact[];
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
 sourceRefs: string[];
 truncation: {
 sharedImpactsTotal: number;
 sharedImpactsOmitted: number;
 scenarioSpecificImpactsTotal: number;
 scenarioSpecificImpactsOmitted: number;
 effectsPerMembershipCap: number;
 sourceRefsPerImpactCap: number;
 };
}

export interface ApiPackageSummary {
 id: string;
 tenantId: string;
 title: string;
 status: PackageStatus;
 proposedDisposition: ProposedDisposition | null;
 createdByUserId: string;
 ownerUserId: string;
 reviewerUserId: string | null;
 comparisonGeneratedAt: string;
 scenarioCount: number;
 comparisonComplete: boolean;
 evidenceCount: number;
 version: number;
 submissionVersion: number;
 submittedByUserId: string | null;
 submittedAt: string | null;
 createdAt: string;
 updatedAt: string;
}

export interface ApiDecisionPackage extends Omit<ApiPackageSummary, 'scenarioCount' | 'comparisonComplete'> {
 description: string | null;
 comparisonSnapshot: ApiComparisonSnapshot;
 summary: string | null;
 observations: string | null;
 limitationsAcknowledged: boolean;
 nextSteps: string | null;
 rationale: string | null;
 withdrawnByUserId: string | null;
 withdrawnAt: string | null;
}

export interface ApiPackageEvidence {
 linkId: string;
 documentId: string;
 fileName: string;
 fileType: string;
 fileSize: number;
 processingStatus: string;
 uploadedByUserId: string | null;
 documentCreatedAt: string;
 linkedByUserId: string;
 linkedAt: string;
 unlinkedByUserId: string | null;
 unlinkedAt: string | null;
}

export interface ApiPackageDecision {
 id: string;
 tenantId: string;
 packageId: string;
 packageTitle: string;
 packageStatus: string;
 decisionType: PackageDecisionType;
 reason: string;
 decidedByUserId: string;
 decidedAt: string;
 submissionVersion: number;
}

export interface ApiSubmissionVersion {
 id: string;
 tenantId: string;
 packageId: string;
 submissionVersion: number;
 title: string;
 description: string | null;
 ownerUserId: string;
 reviewerUserId: string | null;
 proposedDisposition: ProposedDisposition;
 summary: string;
 observations: string;
 limitationsAcknowledged: boolean;
 nextSteps: string;
 rationale: string;
 evidenceRefs: { linkId: string; documentId: string; fileName: string }[];
 submittedByUserId: string;
 submittedAt: string;
}

export interface ApiPackageDetail {
 decisionPackage: ApiDecisionPackage;
 evidence: ApiPackageEvidence[];
 decisions: ApiPackageDecision[];
 versions: ApiSubmissionVersion[];
}

export interface ApiPackagePage {
 items: ApiPackageSummary[];
 total: number;
 limit: number;
 offset: number;
}

export interface PackageListQuery {
 status?: string;
 ownerUserId?: string;
 createdFrom?: string;
 createdTo?: string;
 limit?: number;
 offset?: number;
}

export interface CreatePackageBody {
 title: string;
 description: string | null;
 scenarios: ApiPreviewRequest[];
 ownerUserId: string;
 reviewerUserId: string | null;
}

export interface UpdateDraftBody {
 expectedVersion: number;
 title: string;
 description: string | null;
 ownerUserId: string;
 reviewerUserId: string | null;
 proposedDisposition: ProposedDisposition | null;
 summary: string | null;
 observations: string | null;
 limitationsAcknowledged: boolean;
 nextSteps: string | null;
 rationale: string | null;
}

export const scenarioDecisionsApi = {
 list: (query: PackageListQuery, signal?: AbortSignal) =>
 api.get<ApiPackagePage>('/scenario-decision-packages', {
 params: Object.fromEntries(
 Object.entries(query).filter(([, value]) => value !== undefined),
 ) as Record<string, string | number>,
 signal,
 }),

 create: (body: CreatePackageBody, signal?: AbortSignal) =>
 api.post<ApiPackageDetail>('/scenario-decision-packages', body, { signal }),

 detail: (packageId: string, signal?: AbortSignal) =>
 api.get<ApiPackageDetail>(`/scenario-decision-packages/${packageId}`, { signal }),

 updateDraft: (packageId: string, body: UpdateDraftBody, signal?: AbortSignal) =>
 api.patch<ApiPackageDetail>(`/scenario-decision-packages/${packageId}`, body, { signal }),

 linkEvidence: (packageId: string, documentId: string, signal?: AbortSignal) =>
 api.post<ApiPackageDetail>(
 `/scenario-decision-packages/${packageId}/evidence-links`,
 { documentId },
 { signal },
 ),

 unlinkEvidence: (packageId: string, linkId: string, signal?: AbortSignal) =>
 api.delete<ApiPackageDetail>(
 `/scenario-decision-packages/${packageId}/evidence-links/${linkId}`,
 { signal },
 ),

 submit: (packageId: string, expectedVersion: number, signal?: AbortSignal) =>
 api.post<ApiPackageDetail>(
 `/scenario-decision-packages/${packageId}/submit`,
 { expectedVersion },
 { signal },
 ),

 withdraw: (
 packageId: string,
 expectedVersion: number,
 reason: string | null,
 signal?: AbortSignal,
 ) =>
 api.post<ApiPackageDetail>(
 `/scenario-decision-packages/${packageId}/withdraw`,
 { expectedVersion, reason },
 { signal },
 ),

 revise: (packageId: string, expectedVersion: number, signal?: AbortSignal) =>
 api.post<ApiPackageDetail>(
 `/scenario-decision-packages/${packageId}/revise`,
 { expectedVersion },
 { signal },
 ),

 decide: (
 packageId: string,
 expectedVersion: number,
 decisionType: PackageDecisionType,
 reason: string,
 signal?: AbortSignal,
 ) =>
 api.post<ApiPackageDetail>(
 `/scenario-decision-packages/${packageId}/decisions`,
 { expectedVersion, decisionType, reason },
 { signal },
 ),

 decisionHistory: (limit = 100, offset = 0, signal?: AbortSignal) =>
 api.get<ApiPackageDecision[]>('/scenario-decision-packages/decisions/history', {
 params: { limit, offset },
 signal,
 }),
};
