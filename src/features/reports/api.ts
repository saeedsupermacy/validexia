// src/features/reports/api.ts
import { api } from '../../shared/api/client';
import { ensureTenantContext } from '../../shared/api/session';
import { normalizeApiError } from '../../shared/api/errorHandler';

/**
 * Real backend contract — mirrors ReportingController (backend,
 * /api/v1/reports, M3.15). Reports summarize records currently stored in
 * Validexia. Completeness depends on the data entered and supported
 * integrations. Reports do not independently verify external conditions.
 * Every metric carries its definition and coverage; unsupported metrics are
 * UNAVAILABLE with a null value, never approximated. There is no demo data,
 * no mock chart and no overall risk score in this workspace.
 */

export type Coverage = 'COMPLETE' | 'PARTIAL' | 'UNAVAILABLE';

export interface ApiReportMetric {
 id: string;
 label: string;
 value: number | null;
 numerator: number | null;
 denominator: number | null;
 percentage: number | null;
 definition: string;
 coverage: Coverage;
}

export interface ApiBreakdownRow {
 key: string;
 label: string;
 value: number;
 numerator: number | null;
 denominator: number | null;
 percentage: number | null;
}

export interface ApiBreakdown {
 id: string;
 title: string;
 definition: string;
 coverage: Coverage;
 rows: ApiBreakdownRow[];
}

export interface ApiReportFilters {
 from: string | null;
 to: string | null;
 vendorId: string | null;
 arrangementId: string | null;
 fourthPartyId: string | null;
 systemId: string | null;
 status: string | null;
 severity: string | null;
 ownerUserId: string | null;
 targetType: string | null;
 eventSource: string | null;
}

export interface ApiReport {
 reportType: string;
 title: string;
 description: string;
 generatedAt: string;
 filtersApplied: ApiReportFilters;
 summary: ApiReportMetric[];
 breakdowns: ApiBreakdown[];
 coverage: Coverage;
 limitations: string[];
 disclaimer: string;
 notice: string | null;
}

export interface ApiCatalogueEntry {
 slug: string;
 title: string;
 description: string;
 supportedFilters: string[];
}

export interface ApiCatalogue {
 disclaimer: string;
 reports: ApiCatalogueEntry[];
}

export type ReportFilterValues = Partial<Record<keyof ApiReportFilters, string>>;

/** Filter vocabularies mirror the backend report definitions exactly. */
export const STATUS_OPTIONS: Record<string, string[]> = {
 assessments: ['Draft', 'In Review', 'Approved', 'Rejected'],
 arrangements: ['Active', 'Ended'],
 'fourth-parties': ['UNVERIFIED', 'CONFIRMED', 'REVOKED', 'ENDED'],
 'internal-systems': ['Active', 'Retired', 'Suspended', 'Revoked'],
 remediation: ['OPEN', 'IN_PROGRESS', 'SUBMITTED_FOR_REVIEW', 'REOPENED', 'CLOSED', 'RISK_ACCEPTED'],
 'monitoring-risk-events': [
 'ACTIVE', 'PAUSED', 'CLOSED', 'NEW', 'TRIAGED', 'IN_REVIEW', 'RESOLVED', 'ACCEPTED', 'FALSE_POSITIVE',
 ],
 evidence: ['Pending', 'Processing', 'Ready', 'Failed'],
};

export const SEVERITY_OPTIONS: Record<string, string[]> = {
 assessments: ['Critical', 'High', 'Medium', 'Low'],
 remediation: ['Critical', 'High', 'Medium', 'Low'],
 'monitoring-risk-events': ['LOW', 'MEDIUM', 'HIGH', 'CRITICAL', 'UNASSESSED'],
};

export const TARGET_TYPE_OPTIONS: Record<string, string[]> = {
 'monitoring-risk-events': ['VENDOR', 'FOURTH_PARTY', 'ARRANGEMENT', 'INTERNAL_SYSTEM', 'ACCESS_GRANT'],
 evidence: [
 'VENDOR', 'ARRANGEMENT', 'ASSESSMENT', 'FOURTH_PARTY', 'REMEDIATION_PLAN', 'RISK_EVENT',
 'MONITORING_RECORD', 'ACCESS_GRANT', 'VENDOR_FOURTH_PARTY_RELATIONSHIP',
 'ARRANGEMENT_FOURTH_PARTY_ASSOCIATION',
 ],
};

export const EVENT_SOURCE_OPTIONS: Record<string, string[]> = {
 'monitoring-risk-events': ['INTERNAL_DOMAIN_EVENT', 'MANUAL_OBSERVATION'],
};

export const FILTER_LABELS: Record<string, string> = {
 from: 'From (UTC, inclusive)',
 to: 'To (UTC, exclusive)',
 vendorId: 'Vendor ID',
 arrangementId: 'Arrangement ID',
 fourthPartyId: 'Fourth-party ID',
 systemId: 'Internal system ID',
 status: 'Status',
 severity: 'Severity',
 ownerUserId: 'Owner user ID',
 targetType: 'Target type',
 eventSource: 'Event source',
};

function toParams(filters: ReportFilterValues): Record<string, string> {
 const params: Record<string, string> = {};
 for (const [key, value] of Object.entries(filters)) {
 if (value && value.trim()) params[key] = value.trim();
 }
 return params;
}

export const reportsApi = {
 async catalogue(signal?: AbortSignal): Promise<ApiCatalogue> {
 await ensureTenantContext(signal);
 return api.get<ApiCatalogue>('/reports', { signal });
 },

 async report(slug: string, filters: ReportFilterValues, signal?: AbortSignal): Promise<ApiReport> {
 await ensureTenantContext(signal);
 return api.get<ApiReport>(`/reports/${slug}`, { params: toParams(filters), signal });
 },

 /** CSV export of exactly the report and filters on screen. */
 async exportCsv(slug: string, filters: ReportFilterValues): Promise<{ blob: Blob; fileName: string | null }> {
 await ensureTenantContext();
 return api.getBlob(`/reports/${slug}/export.csv`, { params: toParams(filters) });
 },
};

export function apiErrorMessage(error: unknown): string {
 return normalizeApiError(error).message;
}

export function apiErrorStatus(error: unknown): number {
 return normalizeApiError(error).status;
}
