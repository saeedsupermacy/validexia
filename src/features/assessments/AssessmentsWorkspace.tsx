// src/features/assessments/AssessmentsWorkspace.tsx
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ClipboardList, Search, ArrowRight } from 'lucide-react';
import { Card, CardContent, Button, EmptyState, Eyebrow, CountUp } from '../../shared/ui/core';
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

const STATUS_BADGE: Record<ApiAssessmentStatus, string> = {
 Draft: 'bg-black/[0.04] dark:bg-white/[0.06] text-text-secondary',
 'In Review': 'bg-status-info/10 text-status-info',
 Approved: 'bg-status-success/10 text-status-success',
 Rejected: 'bg-risk-critical/10 text-risk-critical',
};

export function StatusBadge({ status }: { status: ApiAssessmentStatus }) {
 return (
 <span className={`px-3 py-1 rounded-full text-[10px] font-semibold uppercase tracking-wider w-fit ${STATUS_BADGE[status]}`}>
 {status}
 </span>
 );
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
 <div className="space-y-6 max-w-7xl mx-auto pb-28 animate-in fade-in duration-300">
 <div aria-live="polite" className="sr-only">
 {filtered.length} assessment records matched your filter criteria.
 </div>

 <div className="flex flex-col sm:flex-row sm:items-end justify-between gap-4 border-b border-border pb-6">
 <div>
 <Eyebrow>Program</Eyebrow>
 <h1 className="text-page-title">Assessment Portfolio</h1>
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
 <p className="text-body-secondary mt-1 max-w-2xl">
 The tenant's real assessment records from the backend — lifecycle status, claims, and findings. Launching creates a Draft assessment for a real vendor.
 </p>
 </div>
 <div className="flex flex-wrap items-center gap-2">
 <Button type="button" variant="secondary" size="sm" onClick={() => setReviewOpen(true)}>
 Analyst Review
 </Button>
 <Button type="button" variant="primary" size="sm" onClick={() => { setCreateError(null); setIsLaunchOpen(true); }}>
 Launch Assessment
 </Button>
 </div>
 </div>

 {assessments === null && loadError && (
 <Card className="shadow-sm">
 <CardContent className="p-6 text-center space-y-3">
 <p className="text-sm font-semibold text-text-primary">Assessments could not be loaded</p>
 <p className="text-sm text-text-secondary">{loadError}</p>
 <Button variant="primary" size="sm" onClick={() => load()}>Retry</Button>
 </CardContent>
 </Card>
 )}

 {assessments !== null && loadError && (
 <div role="alert" className="rounded-lg border border-status-warning/40 bg-status-warning/10 px-4 py-3 text-sm text-text-primary flex flex-wrap items-center justify-between gap-3">
 <span>The latest refresh failed ({loadError}). Showing the last successfully loaded data — it may be stale.</span>
 <Button variant="secondary" size="sm" onClick={() => load()}>Retry</Button>
 </div>
 )}

 {assessments === null && !loadError && (
 <Card className="shadow-sm">
 <CardContent className="p-6 text-center">
 <p className="text-sm text-text-secondary">Loading assessments…</p>
 </CardContent>
 </Card>
 )}

 {counts && (
 <div className="grid grid-cols-2 md:grid-cols-5 gap-3" role="region" aria-label="Assessment counts by status">
 {[
 { label: 'Total', value: assessments?.length ?? 0 },
 { label: 'Draft', value: counts.Draft },
 { label: 'In Review', value: counts['In Review'] },
 { label: 'Approved', value: counts.Approved },
 { label: 'Rejected', value: counts.Rejected },
 ].map(card => (
 <Card key={card.label} className="shadow-sm border-border-subtle bg-surface">
 <CardContent className="!p-3 flex flex-col items-center justify-center text-center h-20">
 <span className="text-xl font-bold text-text-primary leading-tight"><CountUp value={card.value} /></span>
 <span className="text-[10px] font-semibold uppercase tracking-wider text-text-tertiary mt-1">{card.label}</span>
 </CardContent>
 </Card>
 ))}
 </div>
 )}

 {assessments !== null && (
 <>
 <Card className="shadow-sm">
 <CardContent className="p-4 flex flex-col sm:flex-row items-stretch sm:items-center justify-between gap-4">
 <div className="relative flex-1">
 <label htmlFor="assessmentSearch" className="sr-only">Search assessments and vendors</label>
 <Search aria-hidden="true" size={16} className="absolute left-3.5 top-1/2 -translate-y-1/2 text-text-tertiary" />
 <input
 id="assessmentSearch"
 type="search"
 value={searchQuery}
 onChange={(e) => setSearchQuery(e.target.value)}
 placeholder="Search by vendor, assessment ID, or status…"
 className="w-full bg-black/[0.03] dark:bg-white/[0.04] border border-transparent rounded-lg pl-10 pr-4 py-2 text-sm text-text-primary placeholder:text-text-tertiary focus:outline-none focus:bg-surface focus:border-accent/40 focus:ring-4 focus:ring-accent/10 transition-all"
 />
 </div>
 <div className="flex items-center gap-2">
 <label htmlFor="statusFilterSelect" className="sr-only">Filter by status</label>
 <select
 id="statusFilterSelect"
 value={statusFilter}
 onChange={(e) => setStatusFilter(e.target.value as ApiAssessmentStatus | 'All')}
 className="bg-black/[0.03] dark:bg-white/[0.04] border border-transparent rounded-lg px-3 py-2 text-xs text-text-secondary font-medium focus:outline-none focus:bg-surface focus:border-accent/40 focus:ring-4 focus:ring-accent/10 transition-all cursor-pointer"
 >
 <option value="All">All Statuses</option>
 <option value="Draft">Draft</option>
 <option value="In Review">In Review</option>
 <option value="Approved">Approved</option>
 <option value="Rejected">Rejected</option>
 </select>
 </div>
 </CardContent>
 </Card>

 {filtered.length > 0 ? (
 <Card className="overflow-hidden shadow-sm">
 <div className="overflow-x-auto">
 <table className="w-full text-left text-sm whitespace-nowrap">
 <caption className="sr-only">Assessment records</caption>
 <thead className="text-label">
 <tr>
 <th scope="col" className="py-3 px-5 font-bold uppercase tracking-wider text-[11px]">Vendor</th>
 <th scope="col" className="py-3 px-4 font-bold uppercase tracking-wider text-[11px]">Assessment</th>
 <th scope="col" className="py-3 px-4 font-bold uppercase tracking-wider text-[11px]">Status</th>
 <th scope="col" className="py-3 px-4 font-bold uppercase tracking-wider text-[11px]">Created</th>
 <th scope="col" className="py-3 px-4 font-bold uppercase tracking-wider text-[11px]">Updated</th>
 <th scope="col" className="py-3 px-5 text-right font-bold uppercase tracking-wider text-[11px]"><span className="sr-only">Actions</span></th>
 </tr>
 </thead>
 <tbody className="bg-surface">
 {filtered.map((assessment) => (
 <tr
 key={assessment.id}
 onClick={() => setSelectedId(assessment.id)}
 onKeyDown={(e) => {
 if (e.key === 'Enter' || e.key === ' ') {
 e.preventDefault();
 setSelectedId(assessment.id);
 }
 }}
 tabIndex={0}
 role="button"
 aria-label={`Open assessment for ${vendorDisplayName(assessment.vendorId, names)}`}
 className="hover:bg-surface-hover transition-colors cursor-pointer group focus:bg-surface-hover focus:outline-none focus:ring-2 focus:ring-inset focus:ring-info"
 >
 <td className="py-4 px-5">
 <div className="font-bold text-text-primary flex items-center gap-2">
 <ClipboardList aria-hidden="true" size={16} className="text-text-tertiary shrink-0" />
 <span>{vendorDisplayName(assessment.vendorId, names)}</span>
 </div>
 </td>
 <td className="py-4 px-4">
 <div className="text-xs text-text-secondary font-mono">{shortId(assessment.id)}</div>
 <div className="text-[11px] text-text-tertiary mt-0.5">Created by {userLabel(assessment.createdByUserId)}</div>
 </td>
 <td className="py-4 px-4">
 <StatusBadge status={assessment.status} />
 </td>
 <td className="py-4 px-4 text-xs text-text-secondary">{formatInstant(assessment.createdAt)}</td>
 <td className="py-4 px-4 text-xs text-text-secondary">{formatInstant(assessment.updatedAt)}</td>
 <td className="py-4 px-5 text-right">
 <div aria-hidden="true" className="inline-flex items-center justify-center w-8 h-8 rounded-lg text-text-tertiary group-hover:bg-info group-hover:text-white transition-all shadow-sm border border-transparent group-hover:border-info/20">
 <ArrowRight size={16} />
 </div>
 </td>
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 </Card>
 ) : assessments.length === 0 ? (
 <EmptyState
 icon={ClipboardList}
 title="No Assessments Yet"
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
 <h2 id="launch-title" className="text-base font-bold text-text-primary m-0">Launch Assessment</h2>
 <p className="text-sm text-text-secondary mt-1">Creates a new assessment in Draft status for one of this tenant's vendors. Claims and findings are recorded on the assessment afterwards; nothing is sent anywhere by this action.</p>
 </div>
 <div className="space-y-4">
 <div>
 <label htmlFor="assess-vendor" className="block text-xs font-semibold text-text-secondary mb-1.5">Vendor</label>
 <select
 id="assess-vendor"
 value={launchVendorId}
 onChange={(e) => setLaunchVendorId(e.target.value)}
 className="w-full bg-surface border border-border rounded-lg px-3 py-2 text-sm text-text-primary focus:outline-none focus:ring-2 focus:ring-info"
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
