// src/features/assessments/AssessmentsWorkspace.tsx
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ClipboardList, Search, ArrowRight } from 'lucide-react';
import { Button, EmptyState } from '../../shared/ui/core';
import { PageHeader, MetricStrip, DecisionStamp, DataTable, FilterBar, ReferenceId } from '../../shared/ui/ledger';
import { HeatStrip, Panel } from '../../shared/ui/interiors';
import { getNavParams, clearNavParams, navigateTo } from '../../shared/navigation';
import { showToast } from '../../shared/ui/toast';
import { DeepLinkBanner } from '../../shared/ui/DeepLinkBanner';
import { Dialog } from '../../shared/ui/Dialog';
import { AssessmentDetailWorkspace } from './AssessmentDetailWorkspace';
import { AnalystReviewWorkspace } from './AnalystReviewWorkspace';
import { LatestRequestScope } from '../access-grants/latestRequest';
import { userLabel } from '../access-grants/service';
import {
 loadAssessments,
 loadAssessmentVendors,
 createAssessment,
 apiErrorMessage,
} from './service';
import type { ApiAssessment, ApiAssessmentStatus } from './api';
import type { ApiVendor } from '../vendors/api';
import {
 vendorNameMap,
 vendorDisplayName,
 filterAssessments,
 countByStatus,
 withCreatedAssessment,
 formatInstant,
 shortId,
} from './view';

/**
 * Assessment Portfolio — connected to the real assessments backend
 * (M3.2). Every record shown is a tenant API record; vendor names
 * resolve from the tenant's real vendor directory. The backend model
 * carries no progress, deadline, owner, coverage, or risk fields, so
 * none are shown. There is no demo fallback: a failed load is a
 * retryable error state, and a stale response can never overwrite a
 * newer one (LatestRequestScope owns every list load).
 */

const STATUS_STAMP_TONE: Record<ApiAssessmentStatus, 'approved' | 'rejected' | 'pending' | 'neutral'> = {
 Draft: 'neutral',
 'In Review': 'pending',
 Approved: 'approved',
 Rejected: 'rejected',
};

/** Lifecycle status as a decision stamp: Approved is brass, never generic success. */
export function StatusBadge({ status }: { status: ApiAssessmentStatus }) {
 return <DecisionStamp label={status} tone={STATUS_STAMP_TONE[status]} />;
}

export function AssessmentsWorkspace() {
 // Nav params are consumed once, in state initializers (the
 // access-grants pattern): a deep link may pre-fill the search and
 // may ask for the launch dialog pre-filled for a named vendor.
 const [navParams] = useState(() => {
 const params = getNavParams();
 if (params.search || params.vendorName || params.launchAssessment) clearNavParams();
 return params;
 });
 const navQuery = typeof (navParams.search || navParams.vendorName) === 'string'
 ? (navParams.search || navParams.vendorName) as string
 : null;
 const pendingLaunchRef = useRef<string | null>(
 navParams.launchAssessment === 'true' && typeof navParams.vendorName === 'string'
 ? navParams.vendorName
 : null,
 );

 const [assessments, setAssessments] = useState<ApiAssessment[] | null>(null);
 const [vendors, setVendors] = useState<ApiVendor[]>([]);
 const [loadError, setLoadError] = useState<string | null>(null);
 const [searchQuery, setSearchQuery] = useState(navQuery ?? '');
 const [statusFilter, setStatusFilter] = useState<ApiAssessmentStatus | 'All'>('All');
 const [selectedId, setSelectedId] = useState<string | null>(null);
 const [reviewOpen, setReviewOpen] = useState(false);

 const [deepLink, setDeepLink] = useState<string | null>(navQuery);
 const [deepLinkSource] = useState<string>(
 typeof navParams.from === 'string' ? navParams.from : 'another tab',
 );
 const [deepLinkVendor, setDeepLinkVendor] = useState<string | null>(
 typeof navParams.vendorName === 'string' ? navParams.vendorName : null,
 );

 const [isLaunchOpen, setIsLaunchOpen] = useState(false);
 const [launchVendorId, setLaunchVendorId] = useState('');
 const [creating, setCreating] = useState(false);
 const [createError, setCreateError] = useState<string | null>(null);

 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();

 // The single owner of list loads: the initial load, retries, and
 // post-creation refreshes all go through here, so a slow earlier
 // response can never overwrite a newer one.
 const load = useCallback(() => {
 const scope = scopeRef.current;
 if (!scope) return;
 const request = scope.begin();
 setLoadError(null);
 Promise.all([
 loadAssessments(undefined, request.signal),
 loadAssessmentVendors(request.signal),
 ])
 .then(([result, vendorList]) => {
 if (!request.isLatest()) return;
 setAssessments(result.assessments);
 setVendors(vendorList);
 // A deep link asked to launch an assessment for a named vendor:
 // now that the real directory is here, resolve the name to its id
 // and open the dialog pre-filled. An unknown name opens nothing.
 const pendingName = pendingLaunchRef.current;
 if (pendingName) {
 pendingLaunchRef.current = null;
 const match = vendorList.find(v => v.name === pendingName);
 if (match) {
 setLaunchVendorId(match.id);
 setCreateError(null);
 setIsLaunchOpen(true);
 }
 }
 })
 .catch((error: unknown) => {
 if (!request.isLatest()) return;
 setLoadError(apiErrorMessage(error));
 });
 }, []);

 useEffect(() => { load(); }, [load]);
 useEffect(() => () => scopeRef.current?.abort(), []);

 const names = useMemo(() => vendorNameMap(vendors), [vendors]);
 const launchableVendors = useMemo(() => vendors.filter(v => v.status === 'Active'), [vendors]);

 const handleCreate = async () => {
 if (!launchVendorId || creating) return;
 setCreating(true);
 setCreateError(null);
 try {
 const created = await createAssessment(launchVendorId);
 // The server-returned record joins the list immediately; nothing
 // is simulated.
 setAssessments(prev => withCreatedAssessment(prev, created));
 // Then a fresh load through the SAME shared loader: begin()
 // supersedes and aborts any older in-flight list request (e.g.
 // the refresh started when returning from the detail view), so a
 // stale response can never land afterwards and drop the record
 // just created. The fresh server list contains it.
 load();
 setIsLaunchOpen(false);
 setLaunchVendorId('');
 showToast(`Assessment created for ${vendorDisplayName(created.vendorId, names)}`, 'success');
 } catch (error) {
 setCreateError(apiErrorMessage(error));
 } finally {
 setCreating(false);
 }
 };

 if (reviewOpen) {
 return (
 <AnalystReviewWorkspace
 onBack={() => { setReviewOpen(false); load(); }}
 onOpenAssessment={(id) => { setReviewOpen(false); setSelectedId(id); }}
 />
 );
 }

 if (selectedId) {
 return (
 <AssessmentDetailWorkspace
 assessmentId={selectedId}
 onBack={() => { setSelectedId(null); load(); }}
 />
 );
 }

 const filtered = assessments === null ? [] : filterAssessments(assessments, names, searchQuery, statusFilter);
 const counts = assessments === null ? null : countByStatus(assessments);

 return (
 <div className="space-y-6 pb-28">
 <div aria-live="polite" className="sr-only">
 {filtered.length} assessment records matched your filter criteria.
 </div>

 <PageHeader
 reference="Program"
 title="Assessment portfolio"
 description="The tenant's real assessment records from the backend — lifecycle status, claims, and findings. Launching creates a Draft assessment for a real vendor."
 actions={(
 <>
 <Button type="button" variant="secondary" size="sm" onClick={() => setReviewOpen(true)}>
 Analyst Review
 </Button>
 <Button type="button" variant="primary" size="sm" onClick={() => { setCreateError(null); setIsLaunchOpen(true); }}>
 Launch Assessment
 </Button>
 </>
 )}
 />
 {deepLink && (
 <div className="mt-3">
 <DeepLinkBanner
 label={`Search = "${deepLink}"`}
 source={deepLinkSource}
 count={filtered.length}
 backLabel={deepLinkVendor ? `Back to ${deepLinkVendor}` : undefined}
 onBack={deepLinkVendor ? () => {
 const match = vendors.find(v => v.name === deepLinkVendor);
 navigateTo('vendors', match ? { vendorId: match.id } : { search: deepLinkVendor });
 } : undefined}
 onClear={() => { setDeepLink(null); setDeepLinkVendor(null); setSearchQuery(''); }}
 />
 </div>
 )}

 {assessments === null && loadError && (
 <div className="vx-panel p-5 space-y-3">
 <p className="text-sm font-semibold text-text-primary m-0">Assessments could not be loaded</p>
 <p className="text-sm text-text-secondary m-0">{loadError}</p>
 <Button variant="primary" size="sm" onClick={() => load()}>Retry</Button>
 </div>
 )}

 {assessments !== null && loadError && (
 <div role="alert" className="vx-panel vx-panel-warn px-4 py-3 text-sm text-text-primary flex flex-wrap items-center justify-between gap-3">
 <span>The latest refresh failed ({loadError}). Showing the last successfully loaded data — it may be stale.</span>
 <Button variant="secondary" size="sm" onClick={() => load()}>Retry</Button>
 </div>
 )}

 {assessments === null && !loadError && (
 <div className="vx-panel p-5">
 <p role="status" className="text-sm text-text-secondary m-0">Loading assessments…</p>
 </div>
 )}

 {counts && (
 <MetricStrip
 ariaLabel="Assessment counts by status"
 items={[
 { label: 'Total assessments', value: assessments?.length ?? 0 },
 { label: 'Draft', detail: `of ${assessments?.length ?? 0}`, value: counts.Draft },
 { label: 'In Review', detail: `of ${assessments?.length ?? 0}`, value: counts['In Review'] },
 { label: 'Approved', detail: `of ${assessments?.length ?? 0}`, value: counts.Approved },
 { label: 'Rejected', detail: `of ${assessments?.length ?? 0}`, value: counts.Rejected, tone: counts.Rejected > 0 ? 'critical' : 'default' },
 ]}
 />
 )}

 {counts && (assessments?.length ?? 0) > 0 && (
 <Panel kicker="Lifecycle" title="Assessment pipeline" description="One cell per assessment record, grouped by recorded lifecycle status.">
 <HeatStrip
 ariaLabel={`Assessment lifecycle: ${counts.Draft} draft, ${counts['In Review']} in review, ${counts.Approved} approved, ${counts.Rejected} rejected`}
 cells={[
 ...Array.from({ length: counts.Draft }, () => ({ label: 'Draft', tone: 'none' as const })),
 ...Array.from({ length: counts['In Review'] }, () => ({ label: 'In review', tone: 'info' as const })),
 ...Array.from({ length: counts.Approved }, () => ({ label: 'Approved', tone: 'lime' as const })),
 ...Array.from({ length: counts.Rejected }, () => ({ label: 'Rejected', tone: 'bad' as const })),
 ]}
 />
 </Panel>
 )}

 {assessments !== null && (
 <>
 <FilterBar
 chips={[
 ...(searchQuery ? [{ label: `Search: ${searchQuery}`, onRemove: () => { setDeepLink(null); setDeepLinkVendor(null); setSearchQuery(''); } }] : []),
 ...(statusFilter !== 'All' ? [{ label: `Status: ${statusFilter}`, onRemove: () => setStatusFilter('All') }] : []),
 ]}
 onClearAll={searchQuery || statusFilter !== 'All' ? () => { setDeepLink(null); setDeepLinkVendor(null); setSearchQuery(''); setStatusFilter('All'); } : undefined}
 >
 <div className="relative flex-1 min-w-[220px]">
 <label htmlFor="assessmentSearch" className="sr-only">Search assessments and vendors</label>
 <Search aria-hidden="true" size={16} strokeWidth={1.5} className="absolute left-3 top-1/2 -translate-y-1/2 text-text-tertiary" />
 <input
 id="assessmentSearch"
 type="search"
 value={searchQuery}
 onChange={(e) => setSearchQuery(e.target.value)}
 placeholder="Search by vendor, assessment ID, or status…"
 className="w-full rounded-full shadow-sm pl-9 pr-3 py-1.5 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:border-accent focus:ring-2 focus:ring-accent/20"
 />
 </div>
 <div className="flex items-center gap-2">
 <label htmlFor="statusFilterSelect" className="sr-only">Filter by status</label>
 <select
 id="statusFilterSelect"
 value={statusFilter}
 onChange={(e) => setStatusFilter(e.target.value as ApiAssessmentStatus | 'All')}
 className="rounded-full shadow-sm px-3.5 py-2 text-sm text-text-primary focus:outline-none focus:border-accent focus:ring-2 focus:ring-accent/20 cursor-pointer"
 >
 <option value="All">All Statuses</option>
 <option value="Draft">Draft</option>
 <option value="In Review">In Review</option>
 <option value="Approved">Approved</option>
 <option value="Rejected">Rejected</option>
 </select>
 </div>
 </FilterBar>

 {filtered.length > 0 ? (
 <DataTable
 caption="Assessment records"
 rows={filtered}
 rowKey={(assessment) => assessment.id}
 onRowClick={(assessment) => setSelectedId(assessment.id)}
 rowLabel={(assessment) => `Open assessment for ${vendorDisplayName(assessment.vendorId, names)}`}
 columns={[
 {
 key: 'vendor',
 header: 'Vendor',
 render: (assessment) => (
 <button type="button" onClick={(e) => { e.stopPropagation(); setSelectedId(assessment.id); }} className="font-medium text-text-primary hover:text-accent focus:outline-none focus:ring-2 focus:ring-info rounded inline-flex items-center gap-2 text-left">
 <ClipboardList aria-hidden="true" size={16} strokeWidth={1.5} className="text-text-tertiary shrink-0" />
 <span>{vendorDisplayName(assessment.vendorId, names)}</span>
 </button>
 ),
 },
 {
 key: 'assessment',
 header: 'Assessment',
 render: (assessment) => (
 <>
 <ReferenceId value={assessment.id} label={shortId(assessment.id)} />
 <div className="text-xs text-text-tertiary mt-0.5">Created by {userLabel(assessment.createdByUserId)}</div>
 </>
 ),
 },
 {
 key: 'status',
 header: 'Status',
 render: (assessment) => <StatusBadge status={assessment.status} />,
 },
 {
 key: 'created',
 header: 'Created',
 render: (assessment) => <span className="text-xs text-text-secondary tabular-nums">{formatInstant(assessment.createdAt)}</span>,
 },
 {
 key: 'updated',
 header: 'Updated',
 render: (assessment) => <span className="text-xs text-text-secondary tabular-nums">{formatInstant(assessment.updatedAt)}</span>,
 },
 {
 key: 'actions',
 header: '',
 render: () => <ArrowRight aria-hidden="true" size={16} strokeWidth={1.5} className="text-text-tertiary" />,
 },
 ]}
 />
 ) : assessments.length === 0 ? (
 <EmptyState
 icon={ClipboardList}
 title="No assessments yet"
 description="This tenant has no assessment records. Launch the first assessment for one of your vendors."
 whatItIs="An assessment is the backend record that carries a vendor review's claims, findings, and lifecycle status."
 whyItsEmpty="No assessment has been created for this tenant yet."
 actionLabel="Launch Assessment"
 onAction={() => { setCreateError(null); setIsLaunchOpen(true); }}
 />
 ) : (
 <EmptyState
 icon={ClipboardList}
 title={deepLink ? `No Results for "${deepLink}"` : 'No Assessments Match'}
 description="No real assessment records match your current search or status filter."
 whatItIs="The tenant's assessment records from the backend."
 whyItsEmpty="The current search query or status filter eliminated every record."
 actionLabel="Reset Filters"
 onAction={() => { setDeepLink(null); setSearchQuery(''); setStatusFilter('All'); }}
 />
 )}
 </>
 )}

 <Dialog open={isLaunchOpen} onClose={() => setIsLaunchOpen(false)} title="Launch Assessment" maxWidth="max-w-md">
 <div className="p-6 space-y-5">
 <div>
 <h2 id="launch-title" className="text-base font-semibold text-text-primary m-0">Launch assessment</h2>
 <p className="text-sm text-text-secondary mt-1">Creates a new assessment in Draft status for one of this tenant's vendors. Claims and findings are recorded on the assessment afterwards; nothing is sent anywhere by this action.</p>
 </div>
 <div className="space-y-4">
 <div>
 <label htmlFor="assess-vendor" className="block text-xs font-medium text-text-secondary mb-1.5">Vendor</label>
 <select
 id="assess-vendor"
 value={launchVendorId}
 onChange={(e) => setLaunchVendorId(e.target.value)}
 className="w-full rounded-full shadow-sm px-4 py-2.5 text-sm text-text-primary focus:outline-none focus:ring-2 focus:ring-info"
 >
 <option value="">Select a vendor…</option>
 {launchableVendors.map(v => (
 <option key={v.id} value={v.id}>{v.name}</option>
 ))}
 </select>
 {vendors.length > 0 && launchableVendors.length === 0 && (
 <p className="text-xs text-text-tertiary mt-1.5">No active vendors are available to assess. Terminated vendors cannot start new assessments.</p>
 )}
 </div>
 {createError && (
 <p role="alert" className="text-sm text-risk-critical">{createError}</p>
 )}
 </div>
 <div className="flex justify-end gap-2">
 <Button variant="secondary" size="sm" onClick={() => setIsLaunchOpen(false)}>Cancel</Button>
 <Button variant="primary" size="sm" onClick={handleCreate} disabled={!launchVendorId || creating}>
 {creating ? 'Creating…' : 'Create Assessment'}
 </Button>
 </div>
 </div>
 </Dialog>
 </div>
 );
}
