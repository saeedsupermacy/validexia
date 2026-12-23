// src/features/reports/ReportsWorkspace.tsx
import { useCallback, useEffect, useState } from 'react';
import { BarChart2, Download, FileText, ShieldAlert } from 'lucide-react';
import { Button, Card, CardContent, CardHeader, CardTitle, EmptyState, Eyebrow, Skeleton, StatusBadge } from '../../shared/ui/core';
import { Input } from '../../shared/ui/forms';
import { showToast } from '../../shared/ui/toast';
import {
 EVENT_SOURCE_OPTIONS,
 FILTER_LABELS,
 SEVERITY_OPTIONS,
 STATUS_OPTIONS,
 TARGET_TYPE_OPTIONS,
 apiErrorMessage,
 apiErrorStatus,
 reportsApi,
 type ApiCatalogue,
 type ApiReport,
 type Coverage,
 type ReportFilterValues,
} from './api';

/**
 * Real Reporting workspace (M3.15) — server aggregates only, no demo or mock
 * data and no charts without data. Reports summarize records currently
 * stored in Validexia. Completeness depends on the data entered and
 * supported integrations. Reports do not independently verify external
 * conditions. Every metric shows its definition, denominator and coverage;
 * unsupported metrics are UNAVAILABLE, never approximated. CSV export uses
 * exactly the report and applied filters on screen.
 */

const selectCls = 'flex h-9 w-full rounded-md border border-border-strong bg-surface px-3 py-1 text-body shadow-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';
const labelCls = 'block text-xs font-medium text-text-secondary mb-1';
const UUID_FILTERS = new Set(['vendorId', 'arrangementId', 'fourthPartyId', 'systemId', 'ownerUserId']);

function coverageBadge(coverage: Coverage) {
 const status = coverage === 'COMPLETE' ? 'success' : coverage === 'PARTIAL' ? 'warning' : 'info';
 return <StatusBadge status={status} label={coverage} />;
}

function formatGenerated(iso: string): string {
 const date = new Date(iso);
 return Number.isNaN(date.getTime()) ? iso : date.toLocaleString();
}

/** datetime-local value interpreted as UTC, as the filter labels state. */
function toUtcInstant(value: string): string {
 if (!value) return '';
 return value.length === 16 ? `${value}:00Z` : `${value}Z`;
}

function optionsFor(slug: string, filter: string): string[] | null {
 if (filter === 'status') return STATUS_OPTIONS[slug] ?? null;
 if (filter === 'severity') return SEVERITY_OPTIONS[slug] ?? null;
 if (filter === 'targetType') return TARGET_TYPE_OPTIONS[slug] ?? null;
 if (filter === 'eventSource') return EVENT_SOURCE_OPTIONS[slug] ?? null;
 return null;
}

export function ReportsWorkspace() {
 const [catalogue, setCatalogue] = useState<ApiCatalogue | null>(null);
 const [catalogueError, setCatalogueError] = useState<string | null>(null);
 const [catalogueStatus, setCatalogueStatus] = useState(0);
 const [slug, setSlug] = useState('overview');
 const [draftFilters, setDraftFilters] = useState<ReportFilterValues>({});
 const [appliedFilters, setAppliedFilters] = useState<ReportFilterValues>({});
 const [report, setReport] = useState<ApiReport | null>(null);
 const [reportError, setReportError] = useState<string | null>(null);
 const [loading, setLoading] = useState(false);
 const [exporting, setExporting] = useState(false);

 const loadCatalogue = useCallback(async () => {
 try {
 setCatalogue(await reportsApi.catalogue());
 setCatalogueError(null);
 } catch (error) {
 setCatalogueError(apiErrorMessage(error));
 setCatalogueStatus(apiErrorStatus(error));
 }
 }, []);

 const loadReport = useCallback(async (nextSlug: string, filters: ReportFilterValues) => {
 setLoading(true);
 try {
 setReport(await reportsApi.report(nextSlug, filters));
 setReportError(null);
 } catch (error) {
 setReport(null);
 setReportError(apiErrorMessage(error));
 } finally {
 setLoading(false);
 }
 }, []);

 useEffect(() => {
 void loadCatalogue();
 void loadReport('overview', {});
 }, [loadCatalogue, loadReport]);

 const entry = catalogue?.reports.find((item) => item.slug === slug) ?? null;
 const supportedFilters = entry?.supportedFilters ?? [];

 const selectReport = (nextSlug: string) => {
 setSlug(nextSlug);
 setDraftFilters({});
 setAppliedFilters({});
 void loadReport(nextSlug, {});
 };

 const applyFilters = () => {
 const filters: ReportFilterValues = {};
 for (const name of supportedFilters) {
 const raw = draftFilters[name as keyof ReportFilterValues] ?? '';
 if (!raw.trim()) continue;
 filters[name as keyof ReportFilterValues] =
 name === 'from' || name === 'to' ? toUtcInstant(raw.trim()) : raw.trim();
 }
 setAppliedFilters(filters);
 void loadReport(slug, filters);
 };

 const exportCsv = async () => {
 setExporting(true);
 try {
 const { blob, fileName } = await reportsApi.exportCsv(slug, appliedFilters);
 const url = URL.createObjectURL(blob);
 const anchor = document.createElement('a');
 anchor.href = url;
 anchor.download = fileName ?? `validexia-report-${slug}.csv`;
 document.body.appendChild(anchor);
 anchor.click();
 document.body.removeChild(anchor);
 URL.revokeObjectURL(url);
 } catch (error) {
 showToast(apiErrorMessage(error), 'error');
 } finally {
 setExporting(false);
 }
 };

 const isEmpty = report !== null
 && report.summary.every((metric) => metric.value === null || metric.value === 0)
 && report.breakdowns.every((breakdown) => breakdown.rows.length === 0);

 return (
 <div className="space-y-6 max-w-7xl mx-auto pb-28 animate-in fade-in duration-300">
 <div className="border-b border-border pb-6">
 <Eyebrow>Governance</Eyebrow>
 <h1 className="text-page-title">Reporting</h1>
 <p className="text-body-secondary mt-1">
 Deterministic counts of records stored in this AI third-party risk management platform, each
 with its definition, denominator and coverage.
 </p>
 {catalogue && (
 <p className="text-xs text-text-secondary mt-3 border border-border rounded-lg px-3 py-2 bg-surface">
 {catalogue.disclaimer}
 </p>
 )}
 </div>

 {catalogueError && (
 <Card className="shadow-sm">
 <CardContent className="p-6">
 <EmptyState
 icon={ShieldAlert}
 title={catalogueStatus === 403 ? 'No access to reporting for this tenant' : 'Reports could not be loaded'}
 description={catalogueError}
 whatItIs="Reporting reads tenant-scoped aggregates from the backend."
 whyItsEmpty="The catalogue request failed; no report data is shown rather than placeholder data."
 actionLabel="Retry"
 onAction={() => void loadCatalogue()}
 />
 </CardContent>
 </Card>
 )}

 {!catalogue && !catalogueError && (
 <div className="space-y-3" aria-label="Loading report catalogue">
 <Skeleton className="h-24 w-full" />
 <Skeleton className="h-64 w-full" />
 </div>
 )}

 {catalogue && (
 <div className="grid grid-cols-1 lg:grid-cols-3 gap-6 items-start">
 <Card className="shadow-sm">
 <CardHeader className="border-b border-border px-5 py-4 bg-surface-hover/20">
 <CardTitle className="text-xs font-semibold uppercase tracking-wider flex items-center gap-2">
 <FileText aria-hidden="true" size={15} className="text-info" /> Reports
 </CardTitle>
 </CardHeader>
 <CardContent className="p-4 space-y-2">
 <div className="space-y-1" role="group" aria-label="Report catalogue">
 {catalogue.reports.map((item) => (
 <button
 key={item.slug}
 type="button"
 onClick={() => selectReport(item.slug)}
 aria-pressed={slug === item.slug}
 className={`w-full text-left px-3.5 py-2.5 rounded-lg text-xs transition-all focus:outline-none focus:ring-2 focus:ring-info ${
 slug === item.slug
 ? 'bg-surface text-text-primary shadow-sm border border-border-strong font-bold'
 : 'text-text-secondary hover:bg-surface-hover hover:text-text-primary'
 }`}
 >
 <span className="block font-semibold">{item.title}</span>
 <span className="block mt-0.5 font-normal text-text-tertiary">{item.description}</span>
 </button>
 ))}
 </div>
 </CardContent>
 </Card>

 <div className="lg:col-span-2 space-y-6">
 {entry && (
 <Card className="shadow-sm">
 <CardHeader className="border-b border-border px-5 py-4 bg-surface-hover/20">
 <CardTitle className="text-xs font-semibold uppercase tracking-wider">Filters</CardTitle>
 </CardHeader>
 <CardContent className="p-5 space-y-4">
 <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
 {supportedFilters.map((name) => {
 const options = optionsFor(slug, name);
 const value = draftFilters[name as keyof ReportFilterValues] ?? '';
 const setValue = (next: string) =>
 setDraftFilters((current) => ({ ...current, [name]: next }));
 return (
 <div key={name}>
 <label htmlFor={`report-filter-${name}`} className={labelCls}>
 {FILTER_LABELS[name] ?? name}
 </label>
 {options ? (
 <select
 id={`report-filter-${name}`}
 className={selectCls}
 value={value}
 onChange={(event) => setValue(event.target.value)}
 >
 <option value="">Any</option>
 {options.map((option) => (
 <option key={option} value={option}>{option}</option>
 ))}
 </select>
 ) : name === 'from' || name === 'to' ? (
 <Input
 id={`report-filter-${name}`}
 type="datetime-local"
 value={value}
 onChange={(event) => setValue(event.target.value)}
 />
 ) : (
 <Input
 id={`report-filter-${name}`}
 value={value}
 placeholder={UUID_FILTERS.has(name) ? 'UUID' : ''}
 onChange={(event) => setValue(event.target.value)}
 />
 )}
 </div>
 );
 })}
 </div>
 <p className="text-xs text-text-tertiary">
 Only filters this report supports are shown. Unsupported filters are rejected by the
 server, never silently ignored. Date ranges are half-open [from, to) in UTC.
 </p>
 <div className="flex flex-wrap gap-2">
 <Button type="button" variant="primary" size="sm" onClick={applyFilters} disabled={loading}>
 Apply filters
 </Button>
 <Button
 type="button"
 variant="secondary"
 size="sm"
 onClick={() => { setDraftFilters({}); setAppliedFilters({}); void loadReport(slug, {}); }}
 disabled={loading}
 >
 Clear filters
 </Button>
 <Button type="button" variant="outline" size="sm" onClick={() => void exportCsv()} disabled={exporting || loading || !report}>
 <Download aria-hidden="true" size={14} strokeWidth={1.5} className="mr-1.5" />
 {exporting ? 'Exporting…' : 'Export CSV'}
 </Button>
 </div>
 </CardContent>
 </Card>
 )}

 {loading && (
 <div className="space-y-3" aria-label="Loading report">
 <Skeleton className="h-32 w-full" />
 <Skeleton className="h-64 w-full" />
 </div>
 )}

 {reportError && !loading && (
 <Card className="shadow-sm">
 <CardContent className="p-6">
 <EmptyState
 icon={ShieldAlert}
 title="Report could not be loaded"
 description={reportError}
 whatItIs="The selected report with the applied filters."
 whyItsEmpty="The request was rejected or failed; fix the filters or retry. No placeholder numbers are shown."
 actionLabel="Retry"
 onAction={() => void loadReport(slug, appliedFilters)}
 />
 </CardContent>
 </Card>
 )}

 {report && !loading && (
 <>
 <Card className="shadow-sm">
 <CardHeader className="border-b border-border px-5 py-4 bg-surface-hover/20">
 <CardTitle className="text-base font-bold flex flex-wrap items-center gap-2">
 {report.title} {coverageBadge(report.coverage)}
 </CardTitle>
 </CardHeader>
 <CardContent className="p-5 space-y-3">
 <p className="text-xs text-text-secondary">{report.description}</p>
 <p className="text-xs text-text-tertiary">
 Generated {formatGenerated(report.generatedAt)} · Coverage {report.coverage} — counts
 cover records entered in Validexia; completeness depends on the data entered.
 </p>
 <p className="text-xs text-text-secondary border border-border rounded-lg px-3 py-2">
 {report.disclaimer}
 </p>
 {report.notice && (
 <p className="text-xs text-text-secondary border border-border rounded-lg px-3 py-2">
 {report.notice}
 </p>
 )}
 {isEmpty && (
 <EmptyState
 icon={BarChart2}
 title="No records in scope"
 description="Every count in this report is zero for the applied filters. Zero means no matching records are stored in Validexia; it does not prove the underlying condition is absent."
 whatItIs="A deterministic count of stored records."
 whyItsEmpty="No stored records match this report and filter combination."
 />
 )}
 </CardContent>
 </Card>

 <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
 {report.summary.map((metric) => (
 <Card key={metric.id} className="shadow-sm">
 <CardContent className="p-4 space-y-2">
 <div className="flex items-start justify-between gap-2">
 <span className="text-xs font-semibold text-text-secondary">{metric.label}</span>
 {coverageBadge(metric.coverage)}
 </div>
 <div className="font-mono font-bold text-text-primary text-xl">
 {metric.value === null ? 'UNAVAILABLE' : metric.value}
 {metric.percentage !== null && (
 <span className="text-sm text-text-secondary"> ({metric.percentage}%)</span>
 )}
 </div>
 {metric.denominator !== null && (
 <div className="text-xs text-text-tertiary">
 {metric.numerator ?? metric.value} of {metric.denominator}
 </div>
 )}
 <p className="text-xs text-text-tertiary">{metric.definition}</p>
 </CardContent>
 </Card>
 ))}
 </div>

 {report.breakdowns.map((breakdown) => (
 <Card key={breakdown.id} className="shadow-sm overflow-hidden">
 <CardHeader className="border-b border-border px-5 py-4 bg-surface-hover/20">
 <CardTitle className="text-xs font-semibold uppercase tracking-wider flex flex-wrap items-center gap-2">
 {breakdown.title} {coverageBadge(breakdown.coverage)}
 </CardTitle>
 </CardHeader>
 <CardContent className="p-5 space-y-3">
 <p className="text-xs text-text-tertiary">{breakdown.definition}</p>
 {breakdown.rows.length === 0 ? (
 <p className="text-xs text-text-secondary">No records in scope for this breakdown.</p>
 ) : (
 <div className="overflow-x-auto">
 <table className="w-full text-xs">
 <thead>
 <tr className="text-left text-text-tertiary border-b border-border">
 <th className="py-2 pr-3 font-semibold">Bucket</th>
 <th className="py-2 pr-3 font-semibold">Count</th>
 <th className="py-2 pr-3 font-semibold">Of</th>
 <th className="py-2 font-semibold">Share</th>
 </tr>
 </thead>
 <tbody>
 {breakdown.rows.map((row) => (
 <tr key={row.key} className="border-b border-border-subtle">
 <td className="py-2 pr-3 text-text-primary">{row.label}</td>
 <td className="py-2 pr-3 font-mono">{row.value}</td>
 <td className="py-2 pr-3 font-mono">{row.denominator ?? '—'}</td>
 <td className="py-2 font-mono">
 {row.percentage === null ? '—' : `${row.percentage}%`}
 </td>
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 )}
 </CardContent>
 </Card>
 ))}

 <Card className="shadow-sm">
 <CardHeader className="border-b border-border px-5 py-4 bg-surface-hover/20">
 <CardTitle className="text-xs font-semibold uppercase tracking-wider">Limitations</CardTitle>
 </CardHeader>
 <CardContent className="p-5">
 <ul className="list-disc pl-5 space-y-1 text-xs text-text-secondary">
 {report.limitations.map((limitation) => (
 <li key={limitation}>{limitation}</li>
 ))}
 </ul>
 </CardContent>
 </Card>
 </>
 )}
 </div>
 </div>
 )}
 </div>
 );
}
