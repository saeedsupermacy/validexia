// src/features/reports/ReportsWorkspace.tsx
import { useCallback, useEffect, useState } from 'react';
import { BarChart2, Download, ShieldAlert } from 'lucide-react';
import { Button, EmptyState, Skeleton } from '../../shared/ui/core';
import { DataTable, FilterBar, MetricStrip, PageHeader, SectionHeading, StatusChip } from '../../shared/ui/ledger';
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

const selectCls = 'flex h-8 w-full rounded-md border border-border-strong bg-surface px-3 py-1 text-body transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';
const labelCls = 'block text-xs font-medium text-text-secondary mb-1';
const UUID_FILTERS = new Set(['vendorId', 'arrangementId', 'fourthPartyId', 'systemId', 'ownerUserId']);

function coverageChip(coverage: Coverage) {
 const tone = coverage === 'COMPLETE' ? 'low' : coverage === 'PARTIAL' ? 'moderate' : 'neutral';
 return <StatusChip tone={tone} label={coverage} />;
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

 const clearFilters = () => {
 setDraftFilters({});
 setAppliedFilters({});
 void loadReport(slug, {});
 };

 const appliedChips = Object.entries(appliedFilters)
 .filter((entry): entry is [string, string] => Boolean(entry[1]))
 .map(([name, value]) => ({
 label: `${FILTER_LABELS[name] ?? name}: ${value}`,
 onRemove: () => {
 const next = { ...appliedFilters };
 delete next[name as keyof ReportFilterValues];
 setAppliedFilters(next);
 setDraftFilters((current) => {
 const draft = { ...current };
 delete draft[name as keyof ReportFilterValues];
 return draft;
 });
 void loadReport(slug, next);
 },
 }));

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
 <div className="space-y-6 pb-28">
 <div>
 <PageHeader
 reference="Governance"
 title="Reporting"
 description="Deterministic counts of records stored in this AI third-party risk management platform, each with its definition, denominator and coverage."
 />
 {catalogue && (
 <p className="text-xs text-text-secondary border border-border rounded-md px-3 py-2 bg-surface">
 {catalogue.disclaimer}
 </p>
 )}
 </div>

 {catalogueError && (
 <EmptyState
 icon={ShieldAlert}
 title={catalogueStatus === 403 ? 'No access to reporting for this tenant' : 'Reports could not be loaded'}
 description={catalogueError}
 whatItIs="Reporting reads tenant-scoped aggregates from the backend."
 whyItsEmpty="The catalogue request failed; no report data is shown rather than placeholder data."
 actionLabel="Retry"
 onAction={() => void loadCatalogue()}
 />
 )}

 {!catalogue && !catalogueError && (
 <div className="space-y-3" aria-label="Loading report catalogue">
 <Skeleton className="h-24 w-full" />
 <Skeleton className="h-64 w-full" />
 </div>
 )}

 {catalogue && (
 <div className="grid grid-cols-1 lg:grid-cols-3 gap-6 items-start">
 <section aria-label="Reports">
 <SectionHeading title="Reports" />
 <div className="border border-border bg-surface rounded-md divide-y divide-border-subtle" role="group" aria-label="Report catalogue">
 {catalogue.reports.map((item) => (
 <button
 key={item.slug}
 type="button"
 onClick={() => selectReport(item.slug)}
 aria-pressed={slug === item.slug}
 className={`w-full text-left px-3 py-2.5 text-xs transition-colors focus:outline-none focus:ring-2 focus:ring-info ${
 slug === item.slug
 ? 'bg-selected text-text-primary font-semibold'
 : 'text-text-secondary hover:bg-surface-hover hover:text-text-primary'
 }`}
 >
 <span className="block font-semibold">{item.title}</span>
 <span className="block mt-0.5 font-normal text-text-tertiary">{item.description}</span>
 </button>
 ))}
 </div>
 </section>

 <div className="lg:col-span-2 space-y-6">
 {entry && (
 <section aria-label="Filters" className="border border-border bg-surface rounded-md p-4">
 <SectionHeading title="Filters" />
 <div className="space-y-4">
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
 <FilterBar chips={appliedChips} onClearAll={appliedChips.length > 0 ? clearFilters : undefined}>
 <Button type="button" variant="primary" size="sm" onClick={applyFilters} disabled={loading}>
 Apply filters
 </Button>
 <Button type="button" variant="secondary" size="sm" onClick={clearFilters} disabled={loading}>
 Clear filters
 </Button>
 <Button type="button" variant="outline" size="sm" onClick={() => void exportCsv()} disabled={exporting || loading || !report}>
 <Download aria-hidden="true" size={16} strokeWidth={1.5} className="mr-1.5" />
 {exporting ? 'Exporting…' : 'Export CSV'}
 </Button>
 </FilterBar>
 </div>
 </section>
 )}

 {loading && (
 <div className="space-y-3" aria-label="Loading report">
 <Skeleton className="h-32 w-full" />
 <Skeleton className="h-64 w-full" />
 </div>
 )}

 {reportError && !loading && (
 <EmptyState
 icon={ShieldAlert}
 title="Report could not be loaded"
 description={reportError}
 whatItIs="The selected report with the applied filters."
 whyItsEmpty="The request was rejected or failed; fix the filters or retry. No placeholder numbers are shown."
 actionLabel="Retry"
 onAction={() => void loadReport(slug, appliedFilters)}
 />
 )}

 {report && !loading && (
 <>
 <section aria-label={report.title} className="border border-border bg-surface rounded-md p-4">
 <SectionHeading title={report.title} actions={coverageChip(report.coverage)} />
 <div className="space-y-3">
 <p className="text-xs text-text-secondary">{report.description}</p>
 <p className="text-xs text-text-tertiary">
 Generated {formatGenerated(report.generatedAt)} · Coverage {report.coverage} — counts
 cover records entered in Validexia; completeness depends on the data entered.
 </p>
 <p className="text-xs text-text-secondary border border-border rounded-md px-3 py-2">
 {report.disclaimer}
 </p>
 {report.notice && (
 <p className="text-xs text-text-secondary border border-border rounded-md px-3 py-2">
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
 </div>
 </section>

 <section aria-label="Summary metrics" className="space-y-3">
 <SectionHeading title="Summary" />
 <MetricStrip
 ariaLabel="Report summary metrics"
 items={report.summary.map((metric) => ({
 label: metric.label,
 value: metric.value === null
 ? 'UNAVAILABLE'
 : `${metric.value}${metric.percentage !== null ? ` (${metric.percentage}%)` : ''}`,
 detail: [
 metric.denominator !== null ? `${metric.numerator ?? metric.value} of ${metric.denominator}` : null,
 metric.coverage,
 ].filter(Boolean).join(' · '),
 tone: metric.value === null ? 'warning' as const : 'default' as const,
 }))}
 />
 <DataTable
 caption="Metric definitions, numerators, denominators and coverage"
 columns={[
 { key: 'metric', header: 'Metric', render: (metric) => <span className="font-medium text-text-primary">{metric.label}</span> },
 { key: 'definition', header: 'Definition', render: (metric) => <span className="text-text-secondary">{metric.definition}</span> },
 { key: 'numerator', header: 'Numerator', numeric: true, render: (metric) => <span className="font-mono">{metric.numerator ?? metric.value ?? '—'}</span> },
 { key: 'denominator', header: 'Denominator', numeric: true, render: (metric) => <span className="font-mono">{metric.denominator ?? '—'}</span> },
 { key: 'coverage', header: 'Coverage', render: (metric) => coverageChip(metric.coverage) },
 ]}
 rows={report.summary}
 rowKey={(metric) => metric.id}
 emptyMessage="No summary metrics in this report."
 />
 </section>

 {report.breakdowns.map((breakdown) => (
 <section key={breakdown.id} aria-label={breakdown.title}>
 <SectionHeading title={breakdown.title} actions={coverageChip(breakdown.coverage)} />
 <p className="text-xs text-text-tertiary mb-2">{breakdown.definition}</p>
 <DataTable
 caption={`${breakdown.title} breakdown`}
 columns={[
 { key: 'bucket', header: 'Bucket', render: (row) => <span className="text-text-primary">{row.label}</span> },
 { key: 'count', header: 'Count', numeric: true, render: (row) => <span className="font-mono">{row.value}</span> },
 { key: 'of', header: 'Of', numeric: true, render: (row) => <span className="font-mono">{row.denominator ?? '—'}</span> },
 { key: 'share', header: 'Share', numeric: true, render: (row) => <span className="font-mono">{row.percentage === null ? '—' : `${row.percentage}%`}</span> },
 ]}
 rows={breakdown.rows}
 rowKey={(row) => row.key}
 emptyMessage="No records in scope for this breakdown."
 />
 </section>
 ))}

 <section aria-label="Limitations" className="border border-border bg-surface rounded-md p-4">
 <SectionHeading title="Limitations" />
 <ul className="list-disc pl-5 space-y-1 text-xs text-text-secondary m-0">
 {report.limitations.map((limitation) => (
 <li key={limitation}>{limitation}</li>
 ))}
 </ul>
 </section>
 </>
 )}
 </div>
 </div>
 )}
 </div>
 );
}
