// src/features/fourth-parties/ConcentrationSection.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { Network } from 'lucide-react';
import { Button, Card, CardContent, CardHeader, CardTitle, EmptyState } from '../../shared/ui/core';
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

const inputCls =
 'flex h-9 rounded-md border border-border-strong bg-surface px-3 py-1 text-body shadow-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';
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
 <Card>
 <CardHeader className="border-b border-border px-6 py-4">
 <CardTitle className="text-sm font-semibold uppercase tracking-wider">
 Dependency impact &amp; concentration
 </CardTitle>
 <p className="text-xs text-text-secondary m-0 mt-1 max-w-3xl">
 Confirmed records only: distinct vendors and arrangements behind each fourth party.
 Unverified, revoked and ended claims are excluded from every count and shown separately as
 incomplete. Ranking is most connected by recorded counts — not highest risk, and no score is
 computed.
 </p>
 </CardHeader>
 <CardContent className="p-6 space-y-4">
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
 <div className="grid grid-cols-2 md:grid-cols-4 gap-4">
 {(
 [
 ['Fourth parties with confirmed vendors', overview.fourthPartiesWithConfirmedVendors],
 ['Distinct confirmed vendors', overview.distinctConfirmedVendors],
 ['Distinct confirmed arrangements', overview.distinctConfirmedArrangements],
 ['Confirmed relationships', overview.eligibleRelationships],
 ['Confirmed associations', overview.eligibleAssociations],
 [
 'Incomplete (excluded) records',
 overview.excludedRelationships + overview.excludedAssociations,
 ],
 ['Revoked / ended fourth parties', overview.fourthPartiesRevoked + overview.fourthPartiesEnded],
 ['Unverified dependent-system names', overview.dependentSystemNames],
 ] as [string, number][]
 ).map(([label, value]) => (
 <div key={label} className="rounded-lg border border-border bg-surface p-4">
 <p className="text-xs font-semibold uppercase tracking-wider text-text-tertiary m-0">
 {label}
 </p>
 <p className="text-2xl font-semibold text-text-primary m-0 mt-1">{value}</p>
 </div>
 ))}
 </div>
 )}

 {overview && overview.materialityDistribution.length > 0 && (
 <p className="text-xs text-text-secondary m-0">
 Confirmed arrangements by stored materiality:{' '}
 {overview.materialityDistribution
 .map(count => `${count.arrangements} ${count.materiality}`)
 .join(' · ')}
 . Materiality is the firm&apos;s recorded determination, shown as stored.
 </p>
 )}

 {noConfirmed && (
 <Card className="p-4 border-status-warning">
 <p className="text-sm text-text-secondary m-0">
 No confirmed vendor relationship is recorded yet, so every count below is zero. Unverified
 claims are listed as incomplete — missing confirmation is not proof a dependency does not
 exist. Confirm a relationship above to start concentration analysis.
 </p>
 </Card>
 )}

 <div className="flex flex-wrap items-center gap-2">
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
 </div>

 {result && result.totalEntries === 0 && !filtered && (
 <EmptyState
 icon={Network}
 title="No fourth parties to analyse"
 description="Record a fourth party and confirm a vendor relationship; concentration counts confirmed records only."
 whatItIs="Concentration shows which fourth parties sit behind the most confirmed vendor relationships and arrangements."
 whyItsEmpty="No live fourth-party record exists for this tenant yet."
 />
 )}
 {result && result.totalEntries === 0 && filtered && (
 <p className="text-xs text-text-tertiary text-center py-4 m-0">
 No fourth party matches these filters. Try clearing the type or materiality filter.
 </p>
 )}

 {result?.entries.map(entry => (
 <div
 key={entry.fourthPartyId}
 className="rounded-lg border border-border bg-surface p-3.5 space-y-2"
 >
 <div className="flex flex-wrap items-center justify-between gap-2">
 <p className="text-sm font-semibold text-text-primary m-0">
 {entry.name}{' '}
 <span className="text-xs font-semibold text-text-secondary">
 {PARTY_TYPE_LABELS[entry.partyType] ?? entry.partyType} · Entity{' '}
 {statusLabel(entry.status).toLowerCase()}
 </span>
 </p>
 <Button
 variant="secondary"
 size="sm"
 onClick={() => void openImpact(entry.fourthPartyId)}
 >
 Impact detail
 </Button>
 </div>
 <p className="text-xs text-text-secondary m-0">
 <strong>{entry.confirmedVendorCount}</strong> confirmed vendor(s)
 {entry.confirmedVendors.length > 0 &&
 `: ${entry.confirmedVendors.map(vendor => vendor.vendorName).join(', ')}`}
 {' · '}
 <strong>{entry.confirmedArrangementCount}</strong> confirmed arrangement(s) — share{' '}
 {shareText(entry)} of arrangements with a confirmed association
 {entry.materialityDistribution.length > 0 &&
 ` · ${entry.materialityDistribution
 .map(count => `${count.arrangements} ${count.materiality}`)
 .join(', ')}`}
 </p>
 <p className="text-xs text-text-tertiary m-0">
 Evidence: {entry.hasEvidence ? `${entry.evidenceLinkCount} linked document(s)` : 'none linked'}
 {entry.eligibleRecordsWithoutEvidence > 0 &&
 ` · ${entry.eligibleRecordsWithoutEvidence} confirmed record(s) without evidence`}
 {entry.incompleteCount > 0 &&
 ` · Incomplete (excluded): ${entry.excludedRelationshipCount} relationship(s), ${entry.excludedAssociationCount} association(s) unverified/revoked/ended`}
 </p>
 </div>
 ))}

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
 </CardContent>
 </Card>

 {impactError && (
 <Card className="p-4" role="alert">
 <p className="text-sm text-risk-critical m-0">{impactError}</p>
 </Card>
 )}

 {impact && (
 <Card>
 <CardHeader className="border-b border-border px-6 py-4 flex items-center justify-between">
 <CardTitle className="text-sm font-semibold uppercase tracking-wider">
 {impact.entry.name} — impact detail
 </CardTitle>
 <Button
 variant="secondary"
 size="sm"
 onClick={() => {
 impactIdRef.current = null;
 setImpact(null);
 }}
 >
 Close
 </Button>
 </CardHeader>
 <CardContent className="p-6 space-y-5">
 <p className="text-sm text-text-secondary m-0">{impact.explanation}</p>

 <div>
 <h3 className="text-xs font-semibold uppercase tracking-wider text-text-tertiary">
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
 <h3 className="text-xs font-semibold uppercase tracking-wider text-text-tertiary">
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
 className="rounded-lg border border-border bg-surface p-3.5 space-y-1 mb-2"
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
 <h3 className="text-xs font-semibold uppercase tracking-wider text-text-tertiary">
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
 <h3 className="text-xs font-semibold uppercase tracking-wider text-text-tertiary">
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
 </CardContent>
 </Card>
 )}
 </div>
 );
}
