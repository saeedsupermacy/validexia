// src/features/arrangements/ArrangementsWorkspace.tsx
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ClipboardList, Download, FileText, Network, Pencil, Plus } from 'lucide-react';
import { Button, Card, EmptyState, SectionLabel, StatusBadge } from '../../shared/ui/core';
import { Input, Textarea } from '../../shared/ui/forms';
import { Dialog } from '../../shared/ui/Dialog';
import { TableSkeleton } from '../../shared/ui/loading';
import { showToast } from '../../shared/ui/toast';
import type { TenantContext } from '../../shared/api/session';
import { LatestRequestScope } from '../access-grants/latestRequest';
import type { ApiVendor } from '../vendors/api';
import type { ApiArrangement, ApiArrangementStatus, ApiMateriality, ArrangementCreatePayload, ArrangementUpdatePayload } from './api';
import { apiErrorMessage, createArrangement, loadArrangements, ownerLabel, updateArrangement } from './service';
import { countByMateriality, filterArrangements, formatDate, formatInstant, vendorLabel, vendorNameMap, withCreatedArrangement, type ArrangementFilters } from './view';
import { arrangementsExportFilename, buildArrangementsCsv } from './csv';
import { ArrangementFourthPartiesDialog } from '../fourth-parties/ArrangementFourthPartiesDialog';
import { DocumentEvidenceSection } from '../documents/DocumentEvidenceSection';

/**
 * Arrangements Register (M3.4) — the tenant's persisted register of
 * third-party arrangements and the firm's own materiality determination
 * for each, against the real backend (/api/v1/arrangements). The framing
 * follows the FCA's material third party reporting regime (PS26/2 /
 * FG26/4): materiality is a case-by-case determination the firm records —
 * the platform never computes it, and an entry here is a register record,
 * not a regulatory submission or a claim of compliance.
 *
 * There is no demo data and no local fallback: loading, empty, and error
 * states are rendered honestly from the API result, and every mutation is
 * confirmed by the server response before the UI reflects it.
 */

type FormState = { mode: 'create' } | { mode: 'edit'; arrangement: ApiArrangement };

const UUID_PATTERN = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;

const selectCls = 'flex h-9 w-full rounded-md border border-border-strong bg-surface px-3 py-1 text-body shadow-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';

export function ArrangementsWorkspace() {
 const [arrangements, setArrangements] = useState<ApiArrangement[] | null>(null);
 const [vendors, setVendors] = useState<ApiVendor[]>([]);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [loading, setLoading] = useState(true);
 const [loadError, setLoadError] = useState<string | null>(null);
 const [staleError, setStaleError] = useState<string | null>(null);
 const [vendorsUnavailable, setVendorsUnavailable] = useState(false);
 const [filters, setFilters] = useState<ArrangementFilters>({ search: '', materiality: 'all', status: 'all' });
 const [form, setForm] = useState<FormState | null>(null);
 const [fourthPartiesFor, setFourthPartiesFor] = useState<ApiArrangement | null>(null);
 const [documentsFor, setDocumentsFor] = useState<ApiArrangement | null>(null);
 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();
 const hasLoadedRef = useRef(false);

 const load = useCallback(async () => {
 const request = scopeRef.current!.begin();
 try {
 const result = await loadArrangements(request.signal);
 if (!request.isLatest()) return;
 hasLoadedRef.current = true;
 setArrangements(result.arrangements);
 setVendors(result.vendors);
 setVendorsUnavailable(result.vendorsUnavailable);
 setTenant(result.tenant);
 setLoadError(null);
 setStaleError(null);
 } catch (error) {
 if (!request.isLatest()) return;
 const message = apiErrorMessage(error);
 if (hasLoadedRef.current) setStaleError(message);
 else setLoadError(message);
 } finally {
 if (request.isLatest()) setLoading(false);
 }
 }, []);

 useEffect(() => {
 load();
 return () => scopeRef.current?.abort();
 }, [load]);

 const names = useMemo(() => vendorNameMap(vendors), [vendors]);
 const visible = useMemo(
 () => (arrangements === null ? [] : filterArrangements(arrangements, names, filters)),
 [arrangements, names, filters],
 );
 const counts = useMemo(() => countByMateriality(arrangements ?? []), [arrangements]);

 // Export exactly what is on screen: the loaded records after the active
 // search/materiality/status filters, generated locally from that data.
 const exportCsv = () => {
 const filename = arrangementsExportFilename(new Date());
 const blob = new Blob([buildArrangementsCsv(visible, names)], { type: 'text/csv;charset=utf-8' });
 const url = URL.createObjectURL(blob);
 const link = document.createElement('a');
 link.href = url;
 link.download = filename;
 document.body.appendChild(link);
 link.click();
 link.remove();
 URL.revokeObjectURL(url);
 showToast(`Exported ${visible.length} arrangement${visible.length === 1 ? '' : 's'} to ${filename} — a data export, not a regulatory submission`, 'success');
 };

 return (
 <div>
 <div className="flex flex-wrap items-start justify-between gap-4 mb-6">
 <div>
 <SectionLabel>Program</SectionLabel>
 <h1 className="text-xl font-semibold text-text-primary tracking-tight m-0">Arrangements Register</h1>
 <p className="text-sm text-text-secondary mt-1 m-0 max-w-xl">
 Every third-party arrangement your firm relies on, with the service it provides and your
 firm&apos;s own materiality determination for it — the register a firm maintains under the
 FCA&apos;s material third party reporting regime (PS26/2 / FG26/4). Materiality is your
 determination, recorded here; it is never calculated for you, and this register is not a
 regulatory submission.
 {tenant && <> Showing live data for <span className="font-medium text-text-primary">{tenant.tenantName}</span>.</>}
 </p>
 </div>
 <Button type="button" variant="primary" onClick={() => setForm({ mode: 'create' })}>
 <Plus aria-hidden="true" size={14} strokeWidth={1.5} className="mr-1.5" /> Add arrangement
 </Button>
 </div>

 {loading && arrangements === null && <TableSkeleton rows={5} cols={6} />}

 {!loading && loadError && arrangements === null && (
 <Card className="p-6" role="alert">
 <h2 className="text-sm font-semibold text-text-primary m-0">The arrangements register could not be loaded</h2>
 <p className="text-sm text-text-secondary mt-1">{loadError}</p>
 <Button type="button" variant="outline" size="sm" className="mt-4" onClick={() => load()}>
 Try again
 </Button>
 </Card>
 )}

 {arrangements !== null && (
 <>
 {staleError && (
 <Card className="p-4 mb-4 border-status-warning" role="alert">
 <p className="text-sm text-text-secondary m-0">
 The latest refresh failed ({staleError}). Showing the last successfully loaded data — it may be stale.
 <Button type="button" variant="outline" size="sm" className="ml-3" onClick={() => load()}>
 Retry
 </Button>
 </p>
 </Card>
 )}

 {vendorsUnavailable && (
 <Card className="p-4 mb-4 border-status-warning">
 <p className="text-sm text-text-secondary m-0">
 Vendor names could not be loaded, so vendors are shown by short ID for now. The arrangements themselves loaded normally.
 <Button type="button" variant="outline" size="sm" className="ml-3" onClick={() => load()}>
 Retry
 </Button>
 </p>
 </Card>
 )}

 <div className="flex flex-wrap items-center gap-4 mb-4 text-sm text-text-secondary">
 <span><span className="font-semibold text-text-primary">{arrangements.length}</span> arrangements</span>
 <span><span className="font-semibold text-text-primary">{counts.material}</span> material</span>
 <span><span className="font-semibold text-text-primary">{counts.notMaterial}</span> not material</span>
 <span><span className="font-semibold text-text-primary">{counts.active}</span> active</span>
 <span className="ml-auto">
 <Button type="button" variant="outline" size="sm" onClick={exportCsv} disabled={visible.length === 0} aria-label="Export the visible arrangements as a CSV file">
 <Download aria-hidden="true" size={14} strokeWidth={1.5} className="mr-1.5" /> Export CSV ({visible.length})
 </Button>
 </span>
 </div>

 <div className="flex flex-wrap gap-3 mb-4">
 <div className="w-64">
 <Input
 type="search"
 placeholder="Search vendor, service, function…"
 value={filters.search}
 onChange={e => setFilters(f => ({ ...f, search: e.target.value }))}
 aria-label="Search arrangements"
 />
 </div>
 <div className="w-48">
 <select className={selectCls} value={filters.materiality} onChange={e => setFilters(f => ({ ...f, materiality: e.target.value }))} aria-label="Filter by materiality">
 <option value="all">All materiality</option>
 <option value="Material">Material</option>
 <option value="Not Material">Not Material</option>
 </select>
 </div>
 <div className="w-44">
 <select className={selectCls} value={filters.status} onChange={e => setFilters(f => ({ ...f, status: e.target.value }))} aria-label="Filter by status">
 <option value="all">All statuses</option>
 <option value="Active">Active</option>
 <option value="Ended">Ended</option>
 </select>
 </div>
 </div>

 {arrangements.length === 0 && !loadError ? (
 <EmptyState
 icon={ClipboardList}
 title="No arrangements recorded yet"
 description="Add the arrangements your firm has with its third parties, one per service, with your materiality determination for each."
 whatItIs="This register is the firm's own record of its third-party arrangements and how material each one is — the record the FCA's reporting regime expects a firm to maintain."
 whyItsEmpty="No arrangements have been created for this tenant yet. Nothing is pre-filled or imported."
 actionLabel="Add your first arrangement"
 onAction={() => setForm({ mode: 'create' })}
 />
 ) : visible.length === 0 ? (
 <Card className="p-6">
 <p className="text-sm text-text-secondary m-0">No arrangements match the current filters.</p>
 </Card>
 ) : (
 <Card>
 <div className="overflow-x-auto">
 <table className="w-full text-sm">
 <thead>
 <tr className="border-b border-border-subtle text-left">
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Vendor</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Service / function</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Materiality</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Owner</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Status</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Last updated</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary"><span className="sr-only">Actions</span></th>
 </tr>
 </thead>
 <tbody>
 {visible.map(arrangement => (
 <tr key={arrangement.id} className="border-b border-border-subtle last:border-0 hover:bg-surface-hover/50 transition-colors">
 <td className="px-5 py-3.5 font-medium text-text-primary">{vendorLabel(arrangement, names)}</td>
 <td className="px-5 py-3.5">
 <span className="text-text-primary">{arrangement.serviceName}</span>
 {arrangement.businessFunction && <p className="text-xs text-text-secondary mt-0.5 m-0">{arrangement.businessFunction}</p>}
 {(arrangement.startDate || arrangement.endDate) && (
 <p className="text-xs text-text-tertiary mt-0.5 m-0">{formatDate(arrangement.startDate)} → {formatDate(arrangement.endDate)}</p>
 )}
 </td>
 <td className="px-5 py-3.5">
 {arrangement.materiality === 'Material'
 ? <StatusBadge status="high" label="Material" />
 : <StatusBadge status="low" label="Not Material" />}
 </td>
 <td className="px-5 py-3.5 text-text-secondary">{ownerLabel(arrangement.ownerUserId)}</td>
 <td className="px-5 py-3.5">
 {arrangement.status === 'Active'
 ? <StatusBadge status="success" label="Active" />
 : <StatusBadge status="warning" label="Ended" />}
 </td>
 <td className="px-5 py-3.5 text-text-secondary whitespace-nowrap">{formatInstant(arrangement.updatedAt)}</td>
 <td className="px-5 py-3.5">
 <div className="flex items-center justify-end">
 <Button type="button" variant="ghost" size="sm" onClick={() => setDocumentsFor(arrangement)} aria-label={`Document evidence for ${arrangement.serviceName}`}>
 <FileText aria-hidden="true" size={14} strokeWidth={1.5} />
 </Button>
 <Button type="button" variant="ghost" size="sm" onClick={() => setFourthPartiesFor(arrangement)} aria-label={`Fourth parties for ${arrangement.serviceName}`}>
 <Network aria-hidden="true" size={14} strokeWidth={1.5} />
 </Button>
 <Button type="button" variant="ghost" size="sm" onClick={() => setForm({ mode: 'edit', arrangement })} aria-label={`Edit ${arrangement.serviceName}`}>
 <Pencil aria-hidden="true" size={14} strokeWidth={1.5} />
 </Button>
 </div>
 </td>
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 </Card>
 )}
 </>
 )}

 {fourthPartiesFor && (
 <ArrangementFourthPartiesDialog
 arrangementId={fourthPartiesFor.id}
 arrangementServiceName={fourthPartiesFor.serviceName}
 arrangementMateriality={fourthPartiesFor.materiality}
 vendorId={fourthPartiesFor.vendorId}
 onClose={() => setFourthPartiesFor(null)}
 />
 )}

 {documentsFor && (
 <Dialog
 open
 onClose={() => setDocumentsFor(null)}
 title={`Document evidence — ${documentsFor.serviceName}`}
 maxWidth="max-w-2xl"
 >
 <DocumentEvidenceSection targetType="ARRANGEMENT" targetId={documentsFor.id} />
 </Dialog>
 )}

 {form && (
 <ArrangementFormDialog
 key={form.mode === 'edit' ? form.arrangement.id : 'create'}
 initial={form.mode === 'edit' ? form.arrangement : null}
 vendors={vendors}
 onClose={() => setForm(null)}
 onSaved={saved => {
 setArrangements(prev => {
 const list = prev ?? [];
 return form.mode === 'create'
 ? withCreatedArrangement(list, saved)
 : list.map(a => (a.id === saved.id ? saved : a));
 });
 setForm(null);
 showToast(form.mode === 'create' ? `${saved.serviceName} added to the register` : `${saved.serviceName} updated`, 'success');
 load();
 }}
 />
 )}
 </div>
 );
}

function ArrangementFormDialog({
 initial,
 vendors,
 onClose,
 onSaved,
}: {
 initial: ApiArrangement | null;
 vendors: ApiVendor[];
 onClose: () => void;
 onSaved: (arrangement: ApiArrangement) => void;
}) {
 const [vendorId, setVendorId] = useState(initial?.vendorId ?? '');
 const [serviceName, setServiceName] = useState(initial?.serviceName ?? '');
 const [businessFunction, setBusinessFunction] = useState(initial?.businessFunction ?? '');
 const [description, setDescription] = useState(initial?.description ?? '');
 // A new arrangement starts with NO determination: materiality is the firm's own
 // case-by-case call, so the form must not pre-select one. Editing keeps the saved value.
 const [materiality, setMateriality] = useState<ApiMateriality | ''>(initial?.materiality ?? '');
 const [materialityBasis, setMaterialityBasis] = useState(initial?.materialityBasis ?? '');
 const [ownerUserId, setOwnerUserId] = useState(initial?.ownerUserId ?? '');
 const [status, setStatus] = useState<ApiArrangementStatus>(initial?.status ?? 'Active');
 const [startDate, setStartDate] = useState(initial?.startDate ?? '');
 const [endDate, setEndDate] = useState(initial?.endDate ?? '');
 const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
 const [formError, setFormError] = useState<string | null>(null);
 const [saving, setSaving] = useState(false);

 const submit = async () => {
 const errors: Record<string, string> = {};
 if (!vendorId) errors.vendorId = 'Choose the vendor this arrangement is with';
 if (!serviceName.trim()) errors.serviceName = 'Service is required';
 if (!materiality) errors.materiality = 'Choose a determination — Material or Not Material';
 const trimmedOwner = ownerUserId.trim();
 if (trimmedOwner && !UUID_PATTERN.test(trimmedOwner)) errors.ownerUserId = 'Owner must be a user ID (UUID)';
 if (startDate && endDate && endDate < startDate) errors.endDate = 'End date must not be before the start date';
 setFieldErrors(errors);
 if (Object.keys(errors).length > 0) return;
 setSaving(true);
 setFormError(null);
 const shared = {
 vendorId,
 serviceName: serviceName.trim(),
 businessFunction: businessFunction.trim() || null,
 description: description.trim() || null,
 // Validated non-empty above: the errors gate returns before this point otherwise.
 materiality: materiality as ApiMateriality,
 materialityBasis: materialityBasis.trim() || null,
 ownerUserId: trimmedOwner || null,
 startDate: startDate || null,
 endDate: endDate || null,
 };
 try {
 const saved = initial
 ? await updateArrangement(initial.id, { ...shared, status } satisfies ArrangementUpdatePayload)
 : await createArrangement({ ...shared, status } satisfies ArrangementCreatePayload);
 onSaved(saved);
 } catch (error) {
 setFormError(apiErrorMessage(error));
 setSaving(false);
 }
 };

 return (
 <Dialog open onClose={onClose} title={initial ? 'Edit arrangement' : 'Add arrangement'}>
 <div className="space-y-4">
 <div>
 <label htmlFor="arr-vendor" className="block text-sm font-medium text-text-primary mb-1.5">Vendor</label>
 <select id="arr-vendor" className={selectCls} value={vendorId} onChange={e => setVendorId(e.target.value)}>
 <option value="">Select a vendor…</option>
 {vendors.map(v => (
 <option key={v.id} value={v.id}>{v.name} ({v.code})</option>
 ))}
 </select>
 {vendors.length === 0 && <p className="mt-1.5 text-xs text-text-tertiary m-0">No vendors in the directory yet — add the vendor first, then record the arrangement.</p>}
 {fieldErrors.vendorId && <p className="mt-1.5 text-xs text-risk-critical m-0">{fieldErrors.vendorId}</p>}
 </div>
 <div>
 <label htmlFor="arr-service" className="block text-sm font-medium text-text-primary mb-1.5">Service provided</label>
 <Input id="arr-service" value={serviceName} onChange={e => setServiceName(e.target.value)} placeholder="e.g. Cloud hosting for the payments platform" error={fieldErrors.serviceName} />
 </div>
 <div>
 <label htmlFor="arr-function" className="block text-sm font-medium text-text-primary mb-1.5">Business function supported</label>
 <Input id="arr-function" value={businessFunction} onChange={e => setBusinessFunction(e.target.value)} placeholder="e.g. Retail payments" />
 </div>
 <div>
 <label htmlFor="arr-description" className="block text-sm font-medium text-text-primary mb-1.5">Description</label>
 <Textarea id="arr-description" value={description} onChange={e => setDescription(e.target.value)} placeholder="What the arrangement covers, in plain terms" />
 </div>
 <div>
 <label htmlFor="arr-materiality" className="block text-sm font-medium text-text-primary mb-1.5">Materiality determination</label>
 <select id="arr-materiality" className={selectCls} value={materiality} onChange={e => setMateriality(e.target.value as ApiMateriality | '')}>
 <option value="">Choose a determination…</option>
 <option value="Material">Material</option>
 <option value="Not Material">Not Material</option>
 </select>
 {fieldErrors.materiality && <p className="mt-1.5 text-xs text-risk-critical m-0">{fieldErrors.materiality}</p>}
 <p className="mt-1.5 text-xs text-text-tertiary m-0">
 Your firm&apos;s case-by-case determination: would this arrangement&apos;s disruption or failure cause intolerable harm to clients, risk the stability of the financial system, or cast serious doubt on meeting your obligations? This is separate from the vendor&apos;s criticality tier.
 </p>
 </div>
 <div>
 <label htmlFor="arr-basis" className="block text-sm font-medium text-text-primary mb-1.5">Basis for the determination</label>
 <Textarea id="arr-basis" value={materialityBasis} onChange={e => setMaterialityBasis(e.target.value)} placeholder="The factors weighed: link to regulated activities, size and complexity of the function, effect on continuity, how easily the provider could be replaced…" />
 </div>
 <div className="grid grid-cols-2 gap-4">
 <div>
 <label htmlFor="arr-owner" className="block text-sm font-medium text-text-primary mb-1.5">Owner (user ID)</label>
 <Input id="arr-owner" value={ownerUserId} onChange={e => setOwnerUserId(e.target.value)} placeholder="Optional" error={fieldErrors.ownerUserId} />
 </div>
 <div>
 <label htmlFor="arr-status" className="block text-sm font-medium text-text-primary mb-1.5">Status</label>
 <select id="arr-status" className={selectCls} value={status} onChange={e => setStatus(e.target.value as ApiArrangementStatus)}>
 <option value="Active">Active</option>
 <option value="Ended">Ended</option>
 </select>
 </div>
 <div>
 <label htmlFor="arr-start" className="block text-sm font-medium text-text-primary mb-1.5">Start date</label>
 <Input id="arr-start" type="date" value={startDate} onChange={e => setStartDate(e.target.value)} />
 </div>
 <div>
 <label htmlFor="arr-end" className="block text-sm font-medium text-text-primary mb-1.5">End date</label>
 <Input id="arr-end" type="date" value={endDate} onChange={e => setEndDate(e.target.value)} error={fieldErrors.endDate} />
 </div>
 </div>
 {formError && (
 <p className="text-sm text-risk-critical m-0" role="alert">{formError}</p>
 )}
 <div className="flex justify-end gap-2 pt-1">
 <Button type="button" variant="outline" onClick={onClose} disabled={saving}>Cancel</Button>
 <Button type="button" variant="primary" onClick={submit} disabled={saving}>
 {saving ? 'Saving…' : initial ? 'Save changes' : 'Add arrangement'}
 </Button>
 </div>
 </div>
 </Dialog>
 );
}
