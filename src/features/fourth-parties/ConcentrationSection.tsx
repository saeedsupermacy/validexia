// src/features/fourth-parties/ConcentrationSection.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { Network } from 'lucide-react';
import { Button, EmptyState } from '../../shared/ui/core';
import { DataTable, DetailDrawer, FilterBar, MetricStrip, SectionHeading, StatusChip } from '../../shared/ui/ledger';
import { HeatStrip } from '../../shared/ui/interiors';
import { TableSkeleton } from '../../shared/ui/loading';
import { navigateTo } from '../../shared/navigation';
import type {
 ApiConcentrationEntries,
 ApiConcentrationImpact,
 ApiConcentrationOverview,
 ConcentrationSort,
} from './api';
import {
 PARTY_TYPE_LABELS,
 RELATIONSHIP_TYPE_LABELS,
 SOURCE_KIND_LABELS,
 apiErrorMessage,
 apiErrorStatus,
 loadConcentrationEntries,
 loadConcentrationImpact,
 loadConcentrationOverview,
 statusLabel,
} from './service';
import { LatestRequestScope } from '../access-grants/latestRequest';

/**
 * Fourth-Party Dependency Impact & Concentration (M3.8) — read-only
 * section inside the Fourth Parties workspace. Counts are distinct ids
 * over confirmed records only; unverified/revoked/ended records show as
 * incomplete, never inside a metric. Ranking is "most connected", not
 * highest risk; there is no score. Vendor-associated systems are vendor
 * context, explicitly not fourth-party access. Real API only.
 */

const inputCls = 'flex h-10 rounded-full border border-border bg-surface px-4 py-1 text-sm shadow-sm transition-colors hover:border-border-strong';
const PAGE_SIZE = 25;

function shareText(entry: ApiConcentrationEntries['entries'][number]): string {
 const share = entry.arrangementShare;
 if (share.sharePercent === null) {
 return `${share.numerator} of ${share.denominator} (no denominator yet)`;
 }
 return `${share.numerator} of ${share.denominator} (${share.sharePercent}%)`;
}

export function ConcentrationSection({ refreshKey }: { refreshKey: number }) {
 const [overview, setOverview] = useState<ApiConcentrationOverview | null>(null);
 const [result, setResult] = useState<ApiConcentrationEntries | null>(null);
 const [loading, setLoading] = useState(true);
 const [error, setError] = useState<{ message: string; status: number } | null>(null);
 const [partyType, setPartyType] = useState('all');
 const [materiality, setMateriality] = useState('all');
 const [sort, setSort] = useState<ConcentrationSort>('most_connected');
 const [offset, setOffset] = useState(0);
 const [impact, setImpact] = useState<ApiConcentrationImpact | null>(null);
 const [impactError, setImpactError] = useState<string | null>(null);
 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();
 const impactIdRef = useRef<string | null>(null);

 const load = useCallback(async () => {
 const request = scopeRef.current!.begin();
 try {
 const [loadedOverview, loadedEntries] = await Promise.all([
 loadConcentrationOverview(request.signal),
 loadConcentrationEntries(
 {
 partyType: partyType === 'all' ? undefined : partyType,
 materiality: materiality === 'all' ? undefined : materiality,
 sort,
 limit: PAGE_SIZE,
 offset,
 },
 request.signal,
 ),
 ]);
 if (!request.isLatest()) return;
 setOverview(loadedOverview);
 setResult(loadedEntries);
 setError(null);
 } catch (loadError) {
 if (!request.isLatest()) return;
 setError({ message: apiErrorMessage(loadError), status: apiErrorStatus(loadError) });
 } finally {
 if (request.isLatest()) setLoading(false);
 }
 }, [partyType, materiality, sort, offset]);

 useEffect(() => {
 void load();
 return () => scopeRef.current?.abort();
 }, [load, refreshKey]);

 const openImpact = useCallback(async (fourthPartyId: string) => {
 impactIdRef.current = fourthPartyId;
 setImpactError(null);
 try {
 const loaded = await loadConcentrationImpact(fourthPartyId);
 if (impactIdRef.current === fourthPartyId) setImpact(loaded);
 } catch (loadError) {
 if (impactIdRef.current === fourthPartyId) setImpactError(apiErrorMessage(loadError));
 }
 }, []);

 // Keep an open impact detail in step with claim changes above.
 useEffect(() => {
 if (refreshKey > 0 && impactIdRef.current) void openImpact(impactIdRef.current);
 }, [refreshKey, openImpact]);

 const filtered = partyType !== 'all' || materiality !== 'all';
 const noConfirmed =
 overview !== null && overview.eligibleRelationships === 0 && overview.fourthParties > 0;

 return (
 <div className="space-y-6">
 <section>
 <SectionHeading
 title="Dependency impact & concentration"
 description="Confirmed records only: distinct vendors and arrangements behind each fourth party. Unverified, revoked and ended claims are excluded from every count and shown separately as incomplete. Ranking is most connected by recorded counts — not highest risk, and no score is computed."
 />
 <div className="vx-panel p-5 space-y-4">
 {loading && !result && <TableSkeleton />}
 {error && !result && (
 <div role="alert" className="space-y-2">
 <p className="text-sm font-semibold text-text-primary m-0">
 {error.status === 401 || error.status === 403
 ? 'You do not have permission to view concentration data'
 : 'Concentration data could not be loaded'}
 </p>
 <p className="text-sm text-text-secondary m-0">{error.message}</p>
 <Button variant="primary" size="sm" onClick={() => void load()}>
 Retry
 </Button>
 </div>
 )}
 {error && result && (
 <p role="alert" className="text-xs text-risk-critical m-0">
 Refresh failed ({error.message}); showing the last loaded concentration data.
 </p>
 )}

 {overview && (
 <MetricStrip
 ariaLabel="Concentration counts (confirmed records only)"
 items={[
 { label: 'Fourth parties with confirmed vendors', value: overview.fourthPartiesWithConfirmedVendors },
 { label: 'Distinct confirmed vendors', value: overview.distinctConfirmedVendors },
 { label: 'Distinct confirmed arrangements', value: overview.distinctConfirmedArrangements },
 { label: 'Confirmed relationships', value: overview.eligibleRelationships },
 { label: 'Confirmed associations', value: overview.eligibleAssociations },
 {
 label: 'Incomplete (excluded) records',
 value: overview.excludedRelationships + overview.excludedAssociations,
 detail: `${overview.excludedRelationships} relationships · ${overview.excludedAssociations} associations`,
 },
 {
 label: 'Revoked / ended fourth parties',
 value: overview.fourthPartiesRevoked + overview.fourthPartiesEnded,
 detail: `${overview.fourthPartiesRevoked} revoked · ${overview.fourthPartiesEnded} ended`,
 },
 { label: 'Unverified dependent-system names', value: overview.dependentSystemNames },
 ]}
 />
 )}

 {overview && overview.materialityDistribution.length > 0 && (
 <div>
 <p className="vx-kicker m-0 mb-2">Confirmed arrangements by stored materiality</p>
 <HeatStrip
 ariaLabel={`Materiality distribution: ${overview.materialityDistribution.map(c => `${c.arrangements} ${c.materiality}`).join(', ')}`}
 cells={overview.materialityDistribution.flatMap(count =>
 Array.from({ length: Math.min(count.arrangements, 24) }, () => ({
 label: count.materiality,
 tone: count.materiality === 'Material' ? 'warn' as const : count.materiality === 'Unknown' ? 'none' as const : 'ok' as const,
 title: `${count.arrangements} confirmed arrangement${count.arrangements === 1 ? '' : 's'} stored as ${count.materiality}`,
 })),
 )}
 />
 <p className="text-xs text-text-tertiary mt-2 m-0">
 One cell per confirmed arrangement (capped at 24 per materiality for display; counts above are exact).
 Materiality is the firm&apos;s recorded determination, shown as stored.
 </p>
 </div>
 )}

 {noConfirmed && (
 <div className="vx-panel vx-panel-warn p-5">
 <p className="text-sm text-text-secondary m-0">
 No confirmed vendor relationship is recorded yet, so every count below is zero. Unverified
 claims are listed as incomplete — missing confirmation is not proof a dependency does not
 exist. Confirm a relationship above to start concentration analysis.
 </p>
 </div>
 )}

 <FilterBar
 chips={[
 ...(partyType !== 'all'
 ? [{ label: `Type: ${PARTY_TYPE_LABELS[partyType as keyof typeof PARTY_TYPE_LABELS] ?? partyType}`, onRemove: () => { setPartyType('all'); setOffset(0); } }]
 : []),
 ...(materiality !== 'all'
 ? [{ label: `Materiality: ${materiality}`, onRemove: () => { setMateriality('all'); setOffset(0); } }]
 : []),
 ]}
 onClearAll={() => { setPartyType('all'); setMateriality('all'); setOffset(0); }}
 >
 <select
 aria-label="Sort concentration entries"
 className={inputCls + ' w-52'}
 value={sort}
 onChange={event => {
 setSort(event.target.value as ConcentrationSort);
 setOffset(0);
 }}
 >
 <option value="most_connected">Most connected</option>
 <option value="arrangements_desc">Most confirmed arrangements</option>
 <option value="name_asc">Name A–Z</option>
 </select>
 <select
 aria-label="Filter by fourth-party type"
 className={inputCls + ' w-56'}
 value={partyType}
 onChange={event => {
 setPartyType(event.target.value);
 setOffset(0);
 }}
 >
 <option value="all">All types</option>
 {Object.entries(PARTY_TYPE_LABELS).map(([value, label]) => (
 <option key={value} value={value}>
 {label}
 </option>
 ))}
 </select>
 <select
 aria-label="Filter by arrangement materiality"
 className={inputCls + ' w-52'}
 value={materiality}
 onChange={event => {
 setMateriality(event.target.value);
 setOffset(0);
 }}
 >
 <option value="all">All materialities</option>
 <option value="Material">Has Material arrangements</option>
 <option value="Not Material">Has Not Material arrangements</option>
 <option value="Unknown">Has Unknown materiality</option>
 </select>
 </FilterBar>

 {result && result.totalEntries === 0 && !filtered && (
 <EmptyState
 icon={Network}
 title="No fourth parties to analyse"
 description="Record a fourth party and confirm a vendor relationship; concentration counts confirmed records only."
 whatItIs="Concentration shows which fourth parties sit behind the most confirmed vendor relationships and arrangements."
 whyItsEmpty="No live fourth-party record exists for this tenant yet."
 />
 )}
 {result && (result.entries.length > 0 || filtered) && (
 <DataTable
 caption="Fourth parties by confirmed concentration"
 rows={result.entries}
 rowKey={entry => entry.fourthPartyId}
 emptyMessage="No fourth party matches these filters. Try clearing the type or materiality filter."
 columns={[
 {
 key: 'fourth-party',
 header: 'Fourth party',
 render: entry => (
 <>
 <span className="font-medium text-text-primary">{entry.name}</span>
 <p className="flex flex-wrap items-center gap-1.5 text-xs text-text-secondary m-0 mt-0.5">
 <span>{PARTY_TYPE_LABELS[entry.partyType] ?? entry.partyType}</span>
 <StatusChip
 tone={entry.status === 'CONFIRMED' ? 'low' : entry.status === 'UNVERIFIED' ? 'moderate' : entry.status === 'REVOKED' ? 'critical' : 'neutral'}
 label={`Entity ${statusLabel(entry.status).toLowerCase()}`}
 />
 </p>
 </>
 ),
 },
 {
 key: 'vendors',
 header: 'Confirmed vendors',
 numeric: true,
 render: entry => (
 <span className="text-text-secondary">
 <span className="font-semibold text-text-primary tabular-nums">{entry.confirmedVendorCount}</span>
 {entry.confirmedVendors.length > 0 &&
 `: ${entry.confirmedVendors.map(vendor => vendor.vendorName).join(', ')}`}
 </span>
 ),
 },
 {
 key: 'arrangements',
 header: 'Confirmed arrangements',
 numeric: true,
 render: entry => (
 <span className="text-text-secondary">
 <span className="font-semibold text-text-primary tabular-nums">{entry.confirmedArrangementCount}</span>
 {' — share '}
 {shareText(entry)} of arrangements with a confirmed association
 {entry.materialityDistribution.length > 0 &&
 ` · ${entry.materialityDistribution
 .map(count => `${count.arrangements} ${count.materiality}`)
 .join(', ')}`}
 </span>
 ),
 },
 {
 key: 'evidence',
 header: 'Evidence / incomplete',
 render: entry => (
 <span className="text-xs text-text-tertiary">
 Evidence: {entry.hasEvidence ? `${entry.evidenceLinkCount} linked document(s)` : 'none linked'}
 {entry.eligibleRecordsWithoutEvidence > 0 &&
 ` · ${entry.eligibleRecordsWithoutEvidence} confirmed record(s) without evidence`}
 {entry.incompleteCount > 0 &&
 ` · Incomplete (excluded): ${entry.excludedRelationshipCount} relationship(s), ${entry.excludedAssociationCount} association(s) unverified/revoked/ended`}
 </span>
 ),
 },
 {
 key: 'actions',
 header: 'Actions',
 render: entry => (
 <Button
 variant="secondary"
 size="sm"
 onClick={() => void openImpact(entry.fourthPartyId)}
 >
 Impact detail
 </Button>
 ),
 },
 ]}
 />
 )}

 {result && result.totalEntries > 0 && (
 <div className="flex items-center justify-between pt-2">
 <Button
 variant="secondary"
 size="sm"
 disabled={offset === 0}
 onClick={() => setOffset(Math.max(0, offset - PAGE_SIZE))}
 >
 Previous
 </Button>
 <span className="text-xs text-text-tertiary">
 {result.entries.length === 0 ? 0 : offset + 1}–{offset + result.entries.length} of{' '}
 {result.totalEntries}
 </span>
 <Button
 variant="secondary"
 size="sm"
 disabled={offset + result.entries.length >= result.totalEntries}
 onClick={() => setOffset(offset + PAGE_SIZE)}
 >
 Next
 </Button>
 </div>
 )}

 {overview && overview.gaps.length > 0 && (
 <ul className="text-xs text-text-tertiary m-0 pl-4 space-y-1">
 {overview.gaps.map(gap => (
 <li key={gap}>{gap}</li>
 ))}
 </ul>
 )}
 </div>
 </section>

 {impactError && (
 <div className="vx-panel p-5" role="alert">
 <p className="text-sm text-risk-critical m-0">{impactError}</p>
 </div>
 )}

 {impact && (
 <DetailDrawer
 open
 title={`${impact.entry.name} — impact detail`}
 onClose={() => {
 impactIdRef.current = null;
 setImpact(null);
 }}
 >
 <div className="space-y-5">
 <p className="text-sm text-text-secondary m-0">{impact.explanation}</p>

 <div>
 <h3 className="text-sm font-semibold text-text-primary m-0 mb-2">
 Confirmed vendors (direct relationship claims)
 </h3>
 {impact.entry.confirmedVendors.length === 0 && (
 <p className="text-xs text-text-tertiary">
 No confirmed vendor relationship recorded.
 </p>
 )}
 {impact.entry.confirmedVendors.map(vendor => (
 <div
 key={vendor.vendorId}
 className="flex flex-wrap items-center justify-between gap-2 py-1"
 >
 <p className="text-sm text-text-secondary m-0">
 {vendor.vendorName} ({vendor.vendorStatus}) —{' '}
 {vendor.relationshipTypes
 .map(type => RELATIONSHIP_TYPE_LABELS[type] ?? type)
 .join(', ')}
 {' · Source: '}
 {vendor.sourceKinds.map(kind => SOURCE_KIND_LABELS[kind] ?? kind).join(', ')}
 </p>
 <Button
 variant="secondary"
 size="sm"
 onClick={() =>
 navigateTo('vendors', { vendorId: vendor.vendorId, vendorName: vendor.vendorName })
 }
 >
 Open vendor
 </Button>
 </div>
 ))}
 </div>

 <div>
 <h3 className="text-sm font-semibold text-text-primary m-0 mb-2">
 Confirmed arrangements (association claims)
 </h3>
 {impact.confirmedArrangements.length === 0 && (
 <p className="text-xs text-text-tertiary">
 No confirmed arrangement association recorded. That is missing information, not proof
 no arrangement depends on this fourth party.
 </p>
 )}
 {impact.confirmedArrangements.map(arrangement => (
 <div
 key={arrangement.associationId}
 className="rounded-[14px] border border-border bg-surface p-3.5 space-y-1 mb-2"
 >
 <div className="flex flex-wrap items-center justify-between gap-2">
 <p className="text-sm font-semibold text-text-primary m-0">
 {arrangement.serviceName}{' '}
 <span className="text-xs font-semibold text-text-secondary">
 {arrangement.materiality} · {arrangement.arrangementStatus} · via{' '}
 {arrangement.vendorName}
 </span>
 </p>
 <Button
 variant="secondary"
 size="sm"
 onClick={() =>
 navigateTo('arrangements', { arrangementId: arrangement.arrangementId })
 }
 >
 Open arrangement
 </Button>
 </div>
 {arrangement.materialityBasis && (
 <p className="text-xs text-text-secondary m-0">
 Materiality basis: {arrangement.materialityBasis}
 </p>
 )}
 <p className="text-xs text-text-tertiary m-0">
 Association basis: {arrangement.associationVerificationNote ?? '—'} · Relationship
 basis: {arrangement.relationshipVerificationNote ?? '—'} · Evidence:{' '}
 {arrangement.evidenceDocumentIds.length} linked document(s)
 </p>
 </div>
 ))}
 </div>

 <div>
 <h3 className="text-sm font-semibold text-text-primary m-0 mb-2">
 Vendor-associated system context
 </h3>
 <p className="text-xs text-text-secondary m-0">{impact.systemContextExplanation}</p>
 {impact.vendorAssociatedSystems.length === 0 && (
 <p className="text-xs text-text-tertiary">
 No confirmed, active access grant is recorded for the confirmed vendor(s). No recorded
 grant is not proof of no system access.
 </p>
 )}
 {impact.vendorAssociatedSystems.map(system => (
 <div
 key={system.grantId}
 className="flex flex-wrap items-center justify-between gap-2 py-1"
 >
 <p className="text-sm text-text-secondary m-0">
 {system.vendorName} → {system.systemName} ({system.systemStatus}) —{' '}
 {system.privilegeLevel} via {system.accessMethod} · Grant {system.lifecycleStatus} /{' '}
 {system.verificationStatus} · {system.provenance}
 </p>
 <Button
 variant="secondary"
 size="sm"
 onClick={() => navigateTo('internal-systems', { systemId: system.systemId })}
 >
 Open system
 </Button>
 </div>
 ))}
 </div>

 <div>
 <h3 className="text-sm font-semibold text-text-primary m-0 mb-2">
 Missing information
 </h3>
 {impact.missingInfo.notes.length === 0 && (
 <p className="text-xs text-text-tertiary">
 Nothing missing in the recorded claims for this fourth party.
 </p>
 )}
 <ul className="text-xs text-text-secondary m-0 pl-4 space-y-1">
 {impact.missingInfo.notes.map(note => (
 <li key={note}>{note}</li>
 ))}
 </ul>
 </div>
 </div>
 </DetailDrawer>
 )}
 </div>
 );
}
