// src/features/simulator/ScenarioComparison.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { Eye, FlaskConical, Plus, Trash2 } from 'lucide-react';
import { Button, Card, EmptyState, StatusBadge } from '../../shared/ui/core';
import { navigateTo, type NavParams, type ViewKey } from '../../shared/navigation';
import type {
 ApiComparisonImpact,
 ApiPreviewRequest,
 ApiScenarioComparison,
 ApiScenarioType,
 ApiSimulatorTargets,
} from './api';
import { apiErrorCode, apiErrorMessage, loadTargets, runComparison } from './service';
import { PrepareDecisionPackage } from '../scenario-decisions/PrepareDecisionPackage';

/**
 * Scenario comparison (M3.17) — 2–4 hypothetical scenarios computed by the
 * real backend over one shared snapshot and compared by stable record id.
 * This component holds no scenario logic: selection and form validation
 * only; every count, impact and membership comes from the compare API.
 * There is no overall score, ranking or chart, and no mutation control —
 * a comparison changes nothing and is not saved.
 */

export const COMPARISON_NOTICE =
 'Scenario comparisons are deterministic simulations based on currently stored Validexia records and explicit user-selected assumptions. They do not predict likelihood, establish financial loss or represent external monitoring.';

const selectCls = 'flex h-9 w-full rounded-md border border-border-strong bg-surface px-3 py-1 text-body shadow-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info disabled:opacity-50';

const MIN_SCENARIOS = 2;
const MAX_SCENARIOS = 4;

interface Slot {
 key: number;
 scenarioType: string;
 targetId: string;
 newMateriality: string;
 targets: ApiSimulatorTargets | null;
 targetsLoading: boolean;
 targetsError: string | null;
}

function typeLabel(rawType: string): string {
 const words = rawType
 .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
 .replace(/[_-]+/g, ' ')
 .trim()
 .toLowerCase();
 return words.length === 0 ? rawType : words.charAt(0).toUpperCase() + words.slice(1);
}

function impactDestination(
 impact: ApiComparisonImpact,
): { view: ViewKey; params?: NavParams } | null {
 switch (impact.category.toLowerCase().replace(/[^a-z]/g, '')) {
 case 'vendor':
 return { view: 'vendors', params: { vendorId: impact.recordId, vendorName: impact.label } };
 case 'arrangement':
 return { view: 'arrangements', params: { arrangementId: impact.recordId } };
 case 'internalsystem':
 case 'system':
 return { view: 'internal-systems', params: { systemId: impact.recordId } };
 case 'fourthparty':
 case 'vendorrelationship':
 case 'arrangementassociation':
 return { view: 'fourth-parties' };
 case 'accessgrant':
 return { view: 'access-grants' };
 default:
 return null;
 }
}

function formatGeneratedAt(generatedAt: string): string {
 const parsed = new Date(generatedAt);
 return Number.isNaN(parsed.getTime()) ? generatedAt : parsed.toLocaleString();
}

function membershipText(state: string): string {
 if (state === 'PRESENT') return 'Present';
 if (state === 'NOT_EVALUATED') return 'Not evaluated (refused)';
 return 'Not affected';
}

function ImpactLabel({ impact }: { impact: ApiComparisonImpact }) {
 const destination = impactDestination(impact);
 return (
 <span>
 {destination ? (
 <button
 type="button"
 className="font-medium text-text-primary underline-offset-2 hover:underline text-left"
 onClick={() => navigateTo(destination.view, destination.params)}
 >
 {impact.label}
 </button>
 ) : (
 <span className="font-medium text-text-primary">{impact.label}</span>
 )}
 <span className="block text-xs text-text-secondary">
 {typeLabel(impact.category)} · {impact.recordId}
 </span>
 </span>
 );
}

function ImpactSection({
 title,
 description,
 impacts,
 scenarioNames,
 emptyText,
}: {
 title: string;
 description: string;
 impacts: ApiComparisonImpact[];
 scenarioNames: string[];
 emptyText: string;
}) {
 return (
 <div className="mt-6">
 <h3 className="text-sm font-semibold text-text-primary m-0">
 {title} ({impacts.length})
 </h3>
 <p className="text-sm text-text-secondary mt-1 mb-3">{description}</p>
 {impacts.length === 0 ? (
 <Card className="p-6">
 <p className="text-sm text-text-secondary m-0">{emptyText}</p>
 </Card>
 ) : (
 <Card>
 <div className="overflow-x-auto">
 <table className="w-full text-sm">
 <thead>
 <tr className="border-b border-border-subtle text-left">
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Record</th>
 {scenarioNames.map(name => (
 <th key={name} scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">{name}</th>
 ))}
 </tr>
 </thead>
 <tbody>
 {impacts.map(impact => (
 <tr key={`${impact.category}-${impact.recordId}`} className="border-b border-border-subtle last:border-0 align-top">
 <td className="px-5 py-3.5"><ImpactLabel impact={impact} /></td>
 {impact.membership.map(entry => (
 <td key={entry.scenarioId} className="px-5 py-3.5 text-text-secondary">
 <span className="font-medium text-text-primary">{membershipText(entry.state)}</span>
 {entry.effects.map((effect, index) => (
 <span key={index} className="block text-xs mt-1">
 {effect.direct ? 'Direct' : 'Downstream'}: {effect.before || '—'} → {effect.after || '—'}
 <span className="block">{effect.explanation}</span>
 <span className="block">Source: {effect.path || '—'}</span>
 </span>
 ))}
 </td>
 ))}
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 </Card>
 )}
 </div>
 );
}

export function ScenarioComparison({
 scenarioTypes,
 onPackageCreated,
}: {
 scenarioTypes: ApiScenarioType[];
 onPackageCreated?: (packageId: string) => void;
}) {
 const nextKey = useRef(3);
 const generations = useRef(new Map<number, number>());
 const [slots, setSlots] = useState<Slot[]>(() => [1, 2].map(key => ({
 key,
 scenarioType: scenarioTypes[0]?.type ?? '',
 targetId: '',
 newMateriality: '',
 targets: null,
 targetsLoading: true,
 targetsError: null,
 })));
 const [comparison, setComparison] = useState<ApiScenarioComparison | null>(null);
 const [loading, setLoading] = useState(false);
 const [error, setError] = useState<{ code: string; message: string } | null>(null);
 const runGeneration = useRef(0);

 const scenarioFor = useCallback(
 (scenarioType: string) => scenarioTypes.find(candidate => candidate.type === scenarioType) ?? null,
 [scenarioTypes],
 );

 const loadSlotTargets = useCallback(async (key: number, scenarioType: string) => {
 if (!scenarioType) return;
 const generation = (generations.current.get(key) ?? 0) + 1;
 generations.current.set(key, generation);
 try {
 const targets = await loadTargets(scenarioType);
 if (generations.current.get(key) !== generation) return;
 setSlots(previous => previous.map(slot => (
 slot.key === key ? { ...slot, targets, targetsLoading: false, targetsError: null } : slot
 )));
 } catch (loadError) {
 if (generations.current.get(key) !== generation) return;
 setSlots(previous => previous.map(slot => (
 slot.key === key
 ? { ...slot, targets: null, targetsLoading: false, targetsError: apiErrorMessage(loadError) }
 : slot
 )));
 }
 }, []);

 useEffect(() => {
 slots.forEach(slot => {
 if (slot.targets === null && slot.targetsLoading && !slot.targetsError) {
 void loadSlotTargets(slot.key, slot.scenarioType);
 }
 });
 // Only the initial slots need this; later slots load on add/change.
 // eslint-disable-next-line react-hooks/exhaustive-deps
 }, []);

 const clearResult = () => {
 runGeneration.current += 1;
 setComparison(null);
 setError(null);
 setLoading(false);
 };

 const updateSlot = (key: number, patch: Partial<Slot>) => {
 setSlots(previous => previous.map(slot => (slot.key === key ? { ...slot, ...patch } : slot)));
 clearResult();
 };

 const chooseType = (key: number, scenarioType: string) => {
 updateSlot(key, {
 scenarioType,
 targetId: '',
 newMateriality: '',
 targets: null,
 targetsLoading: true,
 targetsError: null,
 });
 void loadSlotTargets(key, scenarioType);
 };

 const addSlot = () => {
 if (slots.length >= MAX_SCENARIOS) return;
 const key = nextKey.current;
 nextKey.current += 1;
 const scenarioType = scenarioTypes[0]?.type ?? '';
 setSlots(previous => [...previous, {
 key,
 scenarioType,
 targetId: '',
 newMateriality: '',
 targets: null,
 targetsLoading: true,
 targetsError: null,
 }]);
 clearResult();
 void loadSlotTargets(key, scenarioType);
 };

 const removeSlot = (key: number) => {
 if (slots.length <= MIN_SCENARIOS) return;
 setSlots(previous => previous.filter(slot => slot.key !== key));
 clearResult();
 };

 const requests: ApiPreviewRequest[] = slots.map(slot => ({
 scenarioType: slot.scenarioType,
 targetId: slot.targetId,
 newMateriality: scenarioFor(slot.scenarioType)?.requiresMateriality
 ? slot.newMateriality || null
 : null,
 }));

 const validationErrors: string[] = [];
 slots.forEach((slot, index) => {
 const scenario = scenarioFor(slot.scenarioType);
 if (!scenario) validationErrors.push(`Scenario ${index + 1}: choose a scenario type.`);
 if (!slot.targetId) validationErrors.push(`Scenario ${index + 1}: choose an eligible target.`);
 if (scenario?.requiresMateriality && !slot.newMateriality) {
 validationErrors.push(`Scenario ${index + 1}: choose the hypothetical new materiality.`);
 }
 });
 const seen = new Set<string>();
 requests.forEach((request, index) => {
 const identity = `${request.scenarioType}|${request.targetId}|${request.newMateriality ?? ''}`;
 if (request.targetId && seen.has(identity)) {
 validationErrors.push(
 `Scenario ${index + 1} duplicates an earlier scenario (same type, target and parameter); `
 + 'choose a distinct target or parameter.',
 );
 }
 seen.add(identity);
 });
 const canRun = validationErrors.length === 0 && !loading;

 const run = useCallback(async () => {
 const generation = runGeneration.current + 1;
 runGeneration.current = generation;
 setLoading(true);
 setComparison(null);
 setError(null);
 try {
 const result = await runComparison({ scenarios: requests });
 if (runGeneration.current !== generation) return;
 setComparison(result);
 } catch (runError) {
 if (runGeneration.current !== generation) return;
 setError({ code: apiErrorCode(runError), message: apiErrorMessage(runError) });
 } finally {
 if (runGeneration.current === generation) setLoading(false);
 }
 // requests is rebuilt each render from slots; run reads the current one.
 // eslint-disable-next-line react-hooks/exhaustive-deps
 }, [slots, scenarioTypes]);

 const scenarioNames = comparison?.scenarioResults.map(result => result.name) ?? [];
 const allImpacts = comparison === null
 ? []
 : [...comparison.shared, ...comparison.scenarioSpecific].sort((a, b) => (
 a.category.localeCompare(b.category) || a.label.localeCompare(b.label)
 ));

 return (
 <div>
 <Card className="p-4 mb-4 border-status-warning" role="note">
 <p className="text-sm text-text-primary m-0 flex items-start gap-2">
 <FlaskConical aria-hidden="true" size={16} strokeWidth={1.5} className="mt-0.5 shrink-0" />
 <span>{COMPARISON_NOTICE}</span>
 </p>
 </Card>

 <Card className="p-6">
 <h2 className="text-sm font-semibold text-text-primary m-0">
 Compare {MIN_SCENARIOS}–{MAX_SCENARIOS} scenarios
 </h2>
 <p className="text-sm text-text-secondary mt-1">
 Each scenario is an independent single-change hypothetical over the same stored records.
 Scenarios are not combined or applied to one another, and nothing is changed or saved.
 </p>
 <div className="grid gap-5 mt-5">
 {slots.map((slot, index) => {
 const scenario = scenarioFor(slot.scenarioType);
 return (
 <fieldset key={slot.key} className="border border-border-subtle rounded-md p-4 m-0">
 <legend className="text-sm font-semibold text-text-primary px-1">
 Scenario {index + 1}
 </legend>
 <div className="grid gap-4 md:grid-cols-2">
 <div>
 <label htmlFor={`compare-type-${slot.key}`} className="block text-sm font-semibold text-text-primary mb-2">
 Scenario type
 </label>
 <select
 id={`compare-type-${slot.key}`}
 className={selectCls}
 value={slot.scenarioType}
 onChange={e => chooseType(slot.key, e.target.value)}
 >
 {scenarioTypes.map(candidate => (
 <option key={candidate.type} value={candidate.type}>{candidate.label}</option>
 ))}
 </select>
 {scenario && (
 <p className="text-sm text-text-secondary mt-2 mb-0">{scenario.description}</p>
 )}
 </div>
 <div>
 <label htmlFor={`compare-target-${slot.key}`} className="block text-sm font-semibold text-text-primary mb-2">
 Eligible target
 </label>
 <select
 id={`compare-target-${slot.key}`}
 className={selectCls}
 value={slot.targetId}
 disabled={slot.targetsLoading || slot.targets === null || slot.targets.targets.length === 0}
 onChange={e => updateSlot(slot.key, { targetId: e.target.value })}
 >
 <option value="">
 {slot.targetsLoading ? 'Loading eligible targets…' : 'Select an eligible target…'}
 </option>
 {slot.targets?.targets.map(target => (
 <option key={target.id} value={target.id}>
 {target.detail ? `${target.name} — ${target.detail}` : target.name}
 </option>
 ))}
 </select>
 {slot.targets && !slot.targetsLoading && (
 <p className="text-sm text-text-secondary mt-2 mb-0">
 {slot.targets.totalTargets} eligible target(s)
 {slot.targets.truncated && (
 <> — showing the first {slot.targets.targets.length}; more eligible targets exist than are listed here</>
 )}.
 </p>
 )}
 {slot.targets && !slot.targetsLoading && slot.targets.targets.length === 0 && (
 <p className="text-sm text-text-secondary mt-2 mb-0">
 No eligible targets for this scenario yet — only confirmed, active records can be targets.
 </p>
 )}
 {slot.targetsError && (
 <div className="mt-2" role="alert">
 <p className="text-sm text-text-secondary m-0">
 Eligible targets could not be loaded: {slot.targetsError}
 </p>
 <Button
 type="button"
 variant="outline"
 size="sm"
 className="mt-2"
 onClick={() => {
 updateSlot(slot.key, { targetsLoading: true, targetsError: null });
 void loadSlotTargets(slot.key, slot.scenarioType);
 }}
 >
 Try again
 </Button>
 </div>
 )}
 </div>
 {scenario?.requiresMateriality && (
 <div>
 <label htmlFor={`compare-materiality-${slot.key}`} className="block text-sm font-semibold text-text-primary mb-2">
 Hypothetical new materiality
 </label>
 <select
 id={`compare-materiality-${slot.key}`}
 className={selectCls}
 value={slot.newMateriality}
 onChange={e => updateSlot(slot.key, { newMateriality: e.target.value })}
 >
 <option value="">Select a materiality…</option>
 {scenario.materialityOptions.map(option => (
 <option key={option} value={option}>{option}</option>
 ))}
 </select>
 </div>
 )}
 </div>
 {slots.length > MIN_SCENARIOS && (
 <Button
 type="button"
 variant="outline"
 size="sm"
 className="mt-4"
 onClick={() => removeSlot(slot.key)}
 >
 <Trash2 aria-hidden="true" size={14} strokeWidth={1.5} className="mr-2" />
 Remove scenario {index + 1}
 </Button>
 )}
 </fieldset>
 );
 })}
 </div>

 {validationErrors.length > 0 && (
 <div className="mt-5" role="alert">
 <h3 className="text-sm font-semibold text-text-primary m-0">Before running</h3>
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {validationErrors.map(message => <li key={message}>{message}</li>)}
 </ul>
 </div>
 )}

 <div className="flex flex-wrap items-center gap-3 mt-6">
 <Button
 type="button"
 variant="primary"
 size="md"
 disabled={!canRun}
 isLoading={loading}
 onClick={() => void run()}
 >
 <Eye aria-hidden="true" size={14} strokeWidth={1.5} className="mr-2" />
 Run comparison
 </Button>
 {slots.length < MAX_SCENARIOS && (
 <Button type="button" variant="outline" size="md" onClick={addSlot}>
 <Plus aria-hidden="true" size={14} strokeWidth={1.5} className="mr-2" />
 Add scenario
 </Button>
 )}
 <p className="text-xs text-text-secondary m-0">
 Changing any input clears the previous comparison.
 </p>
 </div>
 </Card>

 {loading && (
 <Card className="p-6 mt-4" role="status">
 <p className="text-sm text-text-secondary m-0">
 Computing each scenario over the same stored records…
 </p>
 </Card>
 )}

 {error && !loading && (
 <Card className="p-6 mt-4 border-status-warning" role="alert">
 <h2 className="text-sm font-semibold text-text-primary m-0">
 {error.code === 'VALIDATION_FAILED'
 ? 'The comparison request was not valid'
 : 'The comparison could not be computed'}
 </h2>
 <p className="text-sm text-text-secondary mt-1">{error.message}</p>
 <p className="text-sm text-text-secondary mt-1">
 No comparison was produced and nothing was changed.
 </p>
 <Button type="button" variant="outline" size="sm" className="mt-4" onClick={() => void run()}>
 Run comparison again
 </Button>
 </Card>
 )}

 {comparison && !loading && (
 <div className="mt-6">
 <Card className="p-4 mb-4 border-status-warning" role="note">
 <p className="text-sm text-text-primary m-0">{COMPARISON_NOTICE}</p>
 </Card>

 <div className="flex flex-wrap items-center gap-3 mb-3">
 <h2 className="text-base font-semibold text-text-primary m-0">Comparison overview</h2>
 {comparison.completeness.complete ? (
 <StatusBadge status="success" label="Complete comparison" />
 ) : (
 <StatusBadge status="warning" label="Incomplete comparison" />
 )}
 <span className="text-sm text-text-secondary">
 Generated {formatGeneratedAt(comparison.generatedAt)} · Simulated, not actual
 </span>
 </div>

 {!comparison.completeness.complete && (
 <Card className="p-4 mb-4 border-status-warning" role="alert">
 <p className="text-sm text-text-primary m-0">
 <span className="font-semibold">This comparison is incomplete.</span>{' '}
 Refused scenarios were not evaluated (shown as not evaluated, never as zero), and
 incomplete scenarios may understate recorded relationships.
 </p>
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {comparison.completeness.limitations.map(limitation => (
 <li key={limitation}>{limitation}</li>
 ))}
 </ul>
 </Card>
 )}

 <div className="grid gap-4 md:grid-cols-2">
 {comparison.scenarioResults.map(result => (
 <Card key={result.scenarioId} className="p-5">
 <div className="flex flex-wrap items-center gap-2">
 <h3 className="text-sm font-semibold text-text-primary m-0">{result.name}</h3>
 {result.status === 'REFUSED' ? (
 <StatusBadge status="warning" label="Refused" />
 ) : result.completeness?.complete ? (
 <StatusBadge status="success" label="Completed" />
 ) : (
 <StatusBadge status="warning" label="Completed, incomplete" />
 )}
 </div>
 <p className="text-xs text-text-secondary mt-1 mb-0">
 {typeLabel(result.scenarioType)} · target {result.targetId}
 {result.newMateriality && <> · hypothetical materiality: {result.newMateriality}</>}
 </p>
 {result.status === 'REFUSED' && result.refusal ? (
 <p className="text-sm text-text-secondary mt-3 mb-0" role="alert">
 Refused ({result.refusal.code}): {result.refusal.message} This scenario was not
 evaluated; its absence below is not a zero and not &quot;unaffected&quot;.
 </p>
 ) : (
 <>
 <p className="text-sm text-text-secondary mt-3 mb-0">
 {result.totalAffectedRecords} affected record(s) in total (distinct stable ids;
 entity and relationship categories counted separately).
 </p>
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {result.affectedCountsByCategory.map(count => (
 <li key={count.category}>
 {typeLabel(count.category)}: {count.distinctRecords}
 {' '}({count.directRecords} direct, {count.downstreamRecords} downstream)
 </li>
 ))}
 </ul>
 </>
 )}
 {result.limitations.length > 0 && (
 <ul className="text-xs text-text-secondary mt-3 mb-0 pl-5">
 {result.limitations.map(limitation => <li key={limitation}>{limitation}</li>)}
 </ul>
 )}
 </Card>
 ))}
 </div>

 <Card className="p-5 mt-4">
 <h3 className="text-sm font-semibold text-text-primary m-0">
 Shared and scenario-specific impacts
 </h3>
 <p className="text-sm text-text-secondary mt-1 mb-0">
 {comparison.shared.length} shared impact(s) — the same record, by stable id and
 category, in every scenario — and {comparison.scenarioSpecific.length}{' '}
 scenario-specific impact(s). Matching is by stable id only, never by name.
 </p>
 </Card>

 <ImpactSection
 title="Shared impacts"
 description="The same stable record id and category listed by every scenario."
 impacts={comparison.shared}
 scenarioNames={scenarioNames}
 emptyText={comparison.completeness.refusedScenarioIds.length > 0
 ? 'No impact can be established as shared while a scenario is refused (0 shared).'
 : 'No record is affected in every scenario (0 shared impacts).'}
 />
 <ImpactSection
 title="Scenario-specific impacts"
 description="Records listed by some but not all completed scenarios; refused scenarios show as not evaluated."
 impacts={comparison.scenarioSpecific}
 scenarioNames={scenarioNames}
 emptyText="Every affected record appears in every scenario (0 scenario-specific impacts)."
 />

 <div className="mt-6">
 <h3 className="text-sm font-semibold text-text-primary m-0">
 Side-by-side impacts ({allImpacts.length})
 </h3>
 <p className="text-sm text-text-secondary mt-1 mb-3">
 Rows are affected records grouped by category; columns are scenarios. &quot;Not
 affected&quot; means that completed scenario did not list the record — not proof that
 no dependency exists. &quot;Not evaluated&quot; means the scenario was refused.
 </p>
 {allImpacts.length === 0 ? (
 <EmptyState
 icon={FlaskConical}
 title="No affected records in any scenario"
 description="Every completed scenario listed zero affected records over the confirmed, active records."
 whatItIs="The comparison lists records each hypothetical scenario would affect, matched by stable id."
 whyItsEmpty="No scenario produced an effect. That is a statement about recorded, confirmed relationships — not proof that nothing depends on these records."
 />
 ) : (
 <Card>
 <div className="overflow-x-auto">
 <table className="w-full text-sm">
 <thead>
 <tr className="border-b border-border-subtle text-left">
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Category / record</th>
 {scenarioNames.map(name => (
 <th key={name} scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">{name}</th>
 ))}
 </tr>
 </thead>
 <tbody>
 {allImpacts.map(impact => (
 <tr key={`${impact.category}-${impact.recordId}`} className="border-b border-border-subtle last:border-0 align-top">
 <td className="px-5 py-3.5"><ImpactLabel impact={impact} /></td>
 {impact.membership.map(entry => (
 <td key={entry.scenarioId} className="px-5 py-3.5 text-text-secondary">
 {entry.state === 'PRESENT' ? (
 entry.effects.map((effect, index) => (
 <span key={index} className="block">
 <span className="font-medium text-text-primary">
 {effect.before || '—'} → {effect.after || '—'}
 </span>
 <span className="block text-xs">Source: {effect.path || '—'}</span>
 </span>
 ))
 ) : (
 <span>{membershipText(entry.state)}</span>
 )}
 </td>
 ))}
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 </Card>
 )}
 </div>

 <div className="mt-6">
 <h3 className="text-sm font-semibold text-text-primary m-0">Quantitative differences</h3>
 <p className="text-sm text-text-secondary mt-1 mb-3">
 Values are compared only where every completed scenario produced the metric under the
 same definition over the same starting records. Where a scenario does not produce a
 metric, its individual value is shown as not evaluated — never as zero. There is no
 overall score or ranking.
 </p>
 <Card>
 <div className="overflow-x-auto">
 <table className="w-full text-sm">
 <thead>
 <tr className="border-b border-border-subtle text-left">
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Metric</th>
 {scenarioNames.map(name => (
 <th key={name} scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">{name}</th>
 ))}
 </tr>
 </thead>
 <tbody>
 {comparison.quantitativeDifferences.map(difference => (
 <tr key={difference.metric} className="border-b border-border-subtle last:border-0 align-top">
 <td className="px-5 py-3.5">
 <span className="font-medium text-text-primary">{difference.metric}</span>
 <span className="block text-xs text-text-secondary mt-1">
 {difference.definition} Unit: {difference.unit}.{' '}
 {difference.comparable ? 'Comparable across scenarios.' : 'Not comparable — individual values only.'}
 </span>
 <span className="block text-xs text-text-secondary mt-1">{difference.note}</span>
 </td>
 {difference.values.map(value => (
 <td key={value.scenarioId} className="px-5 py-3.5 text-text-secondary">
 {value.state === 'VALUE' ? (
 <span>
 <span className="font-medium text-text-primary">{value.value}</span>
 {value.changeFromStarting !== null && (
 <span className="block text-xs">
 {value.changeFromStarting > 0
 ? `+${value.changeFromStarting}`
 : value.changeFromStarting}{' '}
 vs starting
 </span>
 )}
 </span>
 ) : (
 <span>Not evaluated</span>
 )}
 </td>
 ))}
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 </Card>
 </div>

 <Card className="p-5 mt-6">
 <h3 className="text-sm font-semibold text-text-primary m-0">Source consistency</h3>
 <p className="text-sm text-text-secondary mt-1 mb-0">
 {comparison.sourceConsistency.description}
 </p>
 <h3 className="text-sm font-semibold text-text-primary mt-5 mb-0">Limitations</h3>
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {comparison.limitations.map(limitation => <li key={limitation}>{limitation}</li>)}
 </ul>
 </Card>

 <PrepareDecisionPackage scenarios={requests} onPackageCreated={onPackageCreated} />
 </div>
 )}
 </div>
 );
}
