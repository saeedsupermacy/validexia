import { useCallback, useEffect, useRef, useState } from 'react';
import { History } from 'lucide-react';
import { Button, Card, CardContent, CardHeader, CardTitle, EmptyState } from '../../shared/ui/core';
import { TableSkeleton } from '../../shared/ui/loading';
import type {
 ApiTrajectoryEntityHistory,
 ApiTrajectoryEvents,
 ApiTrajectoryOverview,
 ApiTrajectorySeries,
 TrajectoryMetric,
} from './api';
import {
 apiErrorMessage,
 apiErrorStatus,
 loadTrajectoryEntityHistory,
 loadTrajectoryEvents,
 loadTrajectoryOverview,
 loadTrajectorySeries,
} from './service';
import { LatestRequestScope } from '../access-grants/latestRequest';

/**
 * Risk Trajectory Intelligence (M3.9) — historical, read-only section in
 * the Fourth Parties workspace. Counts replay confirmed records from audit
 * events; current counts are labelled current, historical points are
 * labelled with their effective time, and a trend is drawn only when the
 * server reports complete coverage. Incomplete history shows the coverage
 * warning plus the event timeline — never a misleading line over gaps.
 * No score, no forecast, no demo history.
 */

const inputCls =
 'flex h-9 rounded-md border border-border-strong bg-surface px-3 py-1 text-body shadow-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info';
const PAGE_SIZE = 25;

const METRICS: { value: TrajectoryMetric; label: string }[] = [
 { value: 'confirmed_vendor_relationships', label: 'Confirmed vendor relationships' },
 { value: 'confirmed_arrangement_associations', label: 'Confirmed arrangement associations' },
 { value: 'confirmed_fourth_parties', label: 'Confirmed fourth parties' },
 { value: 'materiality_distribution', label: 'Materiality distribution (confirmed arrangements)' },
 { value: 'vendor_associated_systems', label: 'Vendor-associated systems (vendor context)' },
];

const CATEGORIES = [
 'FOURTH_PARTY',
 'VENDOR_RELATIONSHIP',
 'ARRANGEMENT_ASSOCIATION',
 'PROMOTION',
 'ARRANGEMENT',
 'ACCESS_GRANT',
 'EVIDENCE',
 'INTERNAL_SYSTEM',
];

function formatAt(iso: string | null): string {
 if (!iso) return '—';
 const date = new Date(iso);
 return Number.isNaN(date.getTime()) ? iso : date.toLocaleString();
}

function actionLabel(action: string): string {
 return action.toLowerCase().split('_').join(' ');
}

function SeriesChart({ series }: { series: ApiTrajectorySeries }) {
 const points = series.points;
 if (points.length === 0) {
 return <p className="text-xs text-text-tertiary">No historical points in this range.</p>;
 }
 const width = 640;
 const height = 160;
 const pad = 24;
 const times = points.map(p => new Date(p.at).getTime());
 const minT = Math.min(...times);
 const maxT = Math.max(...times);
 const maxV = Math.max(1, ...points.map(p => p.value));
 const x = (t: number) =>
 pad + (maxT === minT ? (width - 2 * pad) / 2 : ((t - minT) / (maxT - minT)) * (width - 2 * pad));
 const y = (v: number) => height - pad - (v / maxV) * (height - 2 * pad);
 // Step line: value holds from its event until the next change.
 let path = `M ${x(times[0])} ${y(points[0].value)}`;
 for (let i = 1; i < points.length; i++) {
 path += ` H ${x(times[i])} V ${y(points[i].value)}`;
 }
 return (
 <div>
 <svg
 viewBox={`0 0 ${width} ${height}`}
 className="w-full"
 role="img"
 aria-label={`Historical series, ${points.length} points, latest value ${points[points.length - 1].value}`}
 >
 <path d={path} fill="none" stroke="currentColor" strokeWidth="2" className="text-info" />
 {points.map((point, i) => (
 <circle key={i} cx={x(times[i])} cy={y(point.value)} r="3" className="fill-info" />
 ))}
 </svg>
 <div className="flex justify-between text-xs text-text-tertiary">
 <span>{formatAt(points[0].at)} · {points[0].value}</span>
 <span>
 {formatAt(points[points.length - 1].at)} · {points[points.length - 1].value}
 </span>
 </div>
 {series.points.some(p => p.distribution) && (
 <ul className="text-xs text-text-secondary">
 {series.points
 .filter(p => p.distribution)
 .map((p, i) => (
 <li key={i}>
 {formatAt(p.at)}:{' '}
 {Object.entries(p.distribution ?? {})
 .map(([k, v]) => `${v} ${k}`)
 .join(', ') || 'none'}
 </li>
 ))}
 </ul>
 )}
 </div>
 );
}

export function TrajectorySection({ refreshKey }: { refreshKey: number }) {
 const [overview, setOverview] = useState<ApiTrajectoryOverview | null>(null);
 const [series, setSeries] = useState<ApiTrajectorySeries | null>(null);
 const [events, setEvents] = useState<ApiTrajectoryEvents | null>(null);
 const [metric, setMetric] = useState<TrajectoryMetric>('confirmed_vendor_relationships');
 const [category, setCategory] = useState('all');
 const [from, setFrom] = useState('');
 const [to, setTo] = useState('');
 const [offset, setOffset] = useState(0);
 const [loading, setLoading] = useState(true);
 const [error, setError] = useState<{ message: string; status: number } | null>(null);
 const scopeRef = useRef<LatestRequestScope | null>(null);
 if (scopeRef.current === null) scopeRef.current = new LatestRequestScope();

 const load = useCallback(async () => {
 const request = scopeRef.current!.begin();
 try {
 const range = { from: from || undefined, to: to || undefined };
 const [nextOverview, nextSeries, nextEvents] = await Promise.all([
 loadTrajectoryOverview(request.signal),
 loadTrajectorySeries(metric, range, request.signal),
 loadTrajectoryEvents(
 {
 ...range,
 category: category === 'all' ? undefined : category,
 limit: PAGE_SIZE,
 offset,
 },
 request.signal,
 ),
 ]);
 if (!request.isLatest()) return;
 setOverview(nextOverview);
 setSeries(nextSeries);
 setEvents(nextEvents);
 setError(null);
 } catch (err) {
 if (!request.isLatest()) return;
 setError({ message: apiErrorMessage(err), status: apiErrorStatus(err) });
 } finally {
 if (request.isLatest()) setLoading(false);
 }
 }, [metric, category, from, to, offset]);

 useEffect(() => {
 void load();
 return () => scopeRef.current?.abort();
 }, [load, refreshKey]);

 const coverage = overview?.coverage;

 return (
 <Card>
 <CardHeader className="border-b border-border px-6 py-4">
 <CardTitle className="text-sm font-semibold uppercase tracking-wider flex items-center gap-2">
 <History className="h-4 w-4" /> Risk trajectory — recorded history
 </CardTitle>
 <p className="text-xs text-text-secondary m-0">
 Historical counts replayed from audit events. Current counts are labelled current; a trend
 appears only when history is complete. This is recorded history, not a forecast or risk
 score.
 </p>
 </CardHeader>
 <CardContent className="p-6 space-y-4">
 {loading && !overview && <TableSkeleton />}
 {error && (
 <div role="alert" className="space-y-2">
 <p className="text-sm text-risk-critical m-0">
 {error.status === 403
 ? 'You do not have permission to view trajectory history for this tenant.'
 : error.message}
 </p>
 <Button variant="secondary" size="sm" onClick={() => void load()}>
 Retry
 </Button>
 </div>
 )}
 {overview && coverage && (
 <>
 <div
 className={`rounded-lg border p-3.5 text-sm ${
 coverage.complete
 ? 'border-border bg-surface text-text-secondary'
 : 'border-risk-critical bg-surface text-text-secondary'
 }`}
 role={coverage.complete ? undefined : 'alert'}
 >
 {coverage.complete ? (
 <p className="m-0">
 History complete: {coverage.relevantEventCount} relevant audit events,{' '}
 {formatAt(coverage.earliestEventAt)} to {formatAt(coverage.latestEventAt)}. Chain
 integrity {coverage.integrity.verified ? 'verified' : 'NOT verified'}.
 </p>
 ) : (
 <>
 <p className="m-0 font-semibold">
 History incomplete — trend and net change withheld. The timeline below is the recorded
 history.
 </p>
 <ul className="m-0 mt-1 text-xs">
 {coverage.reasons.map(reason => (
 <li key={reason}>{reason}</li>
 ))}
 </ul>
 </>
 )}
 {coverage.conflicts.length > 0 && (
 <ul className="m-0 mt-1 text-xs">
 {coverage.conflicts.map(conflict => (
 <li key={conflict}>{conflict}</li>
 ))}
 </ul>
 )}
 </div>

 <div className="grid grid-cols-2 md:grid-cols-4 gap-3 text-sm">
 <div>
 <p className="text-xs text-text-tertiary m-0">Current confirmed relationships</p>
 <p className="font-semibold m-0">{overview.current.confirmedVendorRelationships}</p>
 </div>
 <div>
 <p className="text-xs text-text-tertiary m-0">Current confirmed associations</p>
 <p className="font-semibold m-0">{overview.current.confirmedArrangementAssociations}</p>
 </div>
 <div>
 <p className="text-xs text-text-tertiary m-0">Current confirmed fourth parties</p>
 <p className="font-semibold m-0">{overview.current.confirmedFourthParties}</p>
 </div>
 <div>
 <p className="text-xs text-text-tertiary m-0">Vendor-associated systems (current)</p>
 <p className="font-semibold m-0">{overview.current.vendorAssociatedSystems}</p>
 </div>
 </div>
 {overview.netChanges.length > 0 && (
 <p className="text-xs text-text-secondary m-0">
 Net change over reconstructable history:{' '}
 {overview.netChanges
 .map(n => `${n.metric.split('_').join(' ')} ${n.startValue} → ${n.endValue} (${n.netChange >= 0 ? '+' : ''}${n.netChange})`)
 .join(' · ')}
 </p>
 )}

 <div className="flex flex-wrap gap-2 items-end">
 <label className="text-xs text-text-secondary">
 Metric
 <select
 className={inputCls}
 value={metric}
 onChange={e => setMetric(e.target.value as TrajectoryMetric)}
 >
 {METRICS.map(m => (
 <option key={m.value} value={m.value}>
 {m.label}
 </option>
 ))}
 </select>
 </label>
 <label className="text-xs text-text-secondary">
 From
 <input type="date" className={inputCls} value={from} onChange={e => setFrom(e.target.value)} />
 </label>
 <label className="text-xs text-text-secondary">
 To
 <input type="date" className={inputCls} value={to} onChange={e => setTo(e.target.value)} />
 </label>
 <label className="text-xs text-text-secondary">
 Timeline category
 <select
 className={inputCls}
 value={category}
 onChange={e => {
 setCategory(e.target.value);
 setOffset(0);
 }}
 >
 <option value="all">All categories</option>
 {CATEGORIES.map(c => (
 <option key={c} value={c}>
 {c.toLowerCase().split('_').join(' ')}
 </option>
 ))}
 </select>
 </label>
 </div>

 {series &&
 (coverage.complete ? (
 <div className="space-y-1">
 <SeriesChart series={series} />
 <p className="text-xs text-text-tertiary m-0">
 {series.explanation}
 {series.bucketedDaily ? ' Points bucketed to daily last values.' : ''}
 {series.netChange !== null
 ? ` Net change in range: ${series.startValue} → ${series.endValue} (${series.netChange >= 0 ? '+' : ''}${series.netChange}).`
 : ''}
 </p>
 </div>
 ) : (
 <p className="text-xs text-text-tertiary m-0">{series.explanation}</p>
 ))}

 <div>
 <h3 className="text-xs font-semibold uppercase tracking-wider text-text-tertiary">
 Event timeline ({events?.total ?? 0})
 </h3>
 {events && events.events.length === 0 && (
 <EmptyState
 icon={History}
 title="No recorded trajectory events"
 description="No audit events match these filters. Missing events are missing information, not proof nothing happened."
 whatItIs="Trajectory replays audit events into confirmed-record history over time."
 whyItsEmpty="No relevant audit event is recorded for this tenant in the selected range."
 />
 )}
 {events?.events.map(event => (
 <p key={event.seq} className="text-sm text-text-secondary m-0 py-1">
 {formatAt(event.at)} — {actionLabel(event.action)}
 {event.fields.newStatus ? ` → ${event.fields.newStatus.toLowerCase()}` : ''}
 {event.fields.materiality ? ` · materiality ${event.fields.materiality}` : ''}
 <span className="text-xs text-text-tertiary">
 {' '}
 · {event.category.toLowerCase().split('_').join(' ')} ·{' '}
 {event.classification.toLowerCase().split('_').join(' ')} · seq {event.seq}
 </span>
 </p>
 ))}
 {events && events.total > PAGE_SIZE && (
 <div className="flex gap-2 pt-2">
 <Button
 variant="secondary"
 size="sm"
 disabled={offset === 0}
 onClick={() => setOffset(Math.max(0, offset - PAGE_SIZE))}
 >
 Previous
 </Button>
 <Button
 variant="secondary"
 size="sm"
 disabled={offset + PAGE_SIZE >= events.total}
 onClick={() => setOffset(offset + PAGE_SIZE)}
 >
 Next
 </Button>
 </div>
 )}
 </div>

 <ul className="text-xs text-text-tertiary m-0">
 {overview.notes.map(note => (
 <li key={note}>{note}</li>
 ))}
 </ul>
 </>
 )}
 </CardContent>
 </Card>
 );
}

/** Per-fourth-party recorded history for the detail panel (M3.9). */
export function TrajectoryEntityHistory({ fourthPartyId }: { fourthPartyId: string }) {
 const [loaded, setLoaded] = useState<{
 id: string;
 history: ApiTrajectoryEntityHistory | null;
 error: string | null;
 } | null>(null);
 const history = loaded?.id === fourthPartyId ? loaded.history : null;
 const error = loaded?.id === fourthPartyId ? loaded.error : null;

 useEffect(() => {
 let cancelled = false;
 loadTrajectoryEntityHistory('fourth_party', fourthPartyId)
 .then(result => {
 if (!cancelled) setLoaded({ id: fourthPartyId, history: result, error: null });
 })
 .catch(err => {
 if (!cancelled) {
 setLoaded({ id: fourthPartyId, history: null, error: apiErrorMessage(err) });
 }
 });
 return () => {
 cancelled = true;
 };
 }, [fourthPartyId]);

 return (
 <div>
 <h3 className="text-xs font-semibold uppercase tracking-wider text-text-tertiary">
 Recorded history
 </h3>
 {error && <p className="text-sm text-risk-critical m-0">{error}</p>}
 {!history && !error && <p className="text-xs text-text-tertiary">Loading history…</p>}
 {history && (
 <>
 {history.statusIntervals.map((interval, i) => (
 <p key={i} className="text-sm text-text-secondary m-0 py-0.5">
 {interval.status.toLowerCase()} from {formatAt(interval.from)}
 {interval.to ? ` to ${formatAt(interval.to)}` : ' (current)'}
 </p>
 ))}
 {history.distinctVendorSeries ? (
 <p className="text-xs text-text-secondary m-0">
 Distinct confirmed vendors over time:{' '}
 {history.distinctVendorSeries
 .map(p => `${formatAt(p.at)}: ${p.value}`)
 .join(' · ') || 'none recorded'}
 </p>
 ) : (
 <p className="text-xs text-text-tertiary m-0">
 Distinct-vendor history withheld — coverage incomplete.
 </p>
 )}
 {history.events.map(event => (
 <p key={event.seq} className="text-sm text-text-secondary m-0 py-0.5">
 {formatAt(event.at)} — {actionLabel(event.action)}
 </p>
 ))}
 {history.eventsTruncated && (
 <p className="text-xs text-text-tertiary m-0">History truncated to the earliest events.</p>
 )}
 {history.notes.map(note => (
 <p key={note} className="text-xs text-text-tertiary m-0">
 {note}
 </p>
 ))}
 </>
 )}
 </div>
 );
}
