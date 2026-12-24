// src/features/simulator/SimulatorWorkspace.tsx
import { useCallback, useEffect, useRef, useState } from 'react';
import { ArrowRight, Eye, FlaskConical } from 'lucide-react';
import { Button, Card, EmptyState, SectionLabel, StatusBadge } from '../../shared/ui/core';
import { TableSkeleton } from '../../shared/ui/loading';
import { navigateTo, type NavParams, type ViewKey } from '../../shared/navigation';
import type { TenantContext } from '../../shared/api/session';
import { LatestRequestScope } from '../access-grants/latestRequest';
import type {
 ApiScenarioType,
 ApiSimulatorCounts,
 ApiSimulatorEffect,
 ApiSimulatorPreview,
 ApiSimulatorTargets,
} from './api';
import {
 apiErrorCode,
 apiErrorMessage,
 apiErrorStatus,
 loadScenarioTypes,
 loadTargets,
 runPreview,
} from './service';
import { ScenarioComparison } from './ScenarioComparison';
import { ScenarioDecisionPackages } from '../scenario-decisions/ScenarioDecisionPackages';

/**
 * Risk Flight Simulator (M3.10) — hypothetical previews over confirmed,
 * active records from the real backend (/api/v1/risk-simulator).
 *
 * A preview is computed in memory and changes nothing: there is no save,
 * apply or execute action anywhere in this workspace, and refreshing the
 * page leaves no applied claim behind. Results are counts, materiality
 * distributions and per-record before/after states with traceable paths,
 * direct effects separated from downstream ones. Excluded records
 * (unverified, terminal, legacy name-only) are counted with reasons,
 * never folded into a metric. No demo data, no local fallback: loading,
 * empty and error states render honestly, and zero is shown as zero.
 */

const selectCls = 'flex h-9 w-full rounded-md border border-border-strong bg-surface px-3 py-1 text-body shadow-sm transition-colors hover:border-text-secondary focus:outline-none focus:ring-2 focus:ring-info disabled:opacity-50';

const COUNT_LABELS: { field: keyof ApiSimulatorCounts; label: string }[] = [
 { field: 'vendors', label: 'Vendors' },
 { field: 'arrangements', label: 'Arrangements' },
 { field: 'fourthParties', label: 'Fourth parties' },
 { field: 'eligibleRelationships', label: 'Eligible relationships' },
 { field: 'eligibleAssociations', label: 'Eligible associations' },
 { field: 'activeConfirmedGrants', label: 'Active confirmed grants' },
 { field: 'systemsWithRecordedAccess', label: 'Systems with recorded access' },
];

const EXCLUDED_LABELS: { field: Exclude<keyof ApiSimulatorPreview['excluded'], 'notes'>; label: string }[] = [
 { field: 'unverifiedRelationships', label: 'Unverified relationships' },
 { field: 'terminalRelationships', label: 'Terminal relationships (revoked/ended)' },
 { field: 'unverifiedAssociations', label: 'Unverified associations' },
 { field: 'terminalAssociations', label: 'Revoked or ended associations' },
 { field: 'associationsExcludedForParent', label: 'Associations excluded with their parent' },
 { field: 'grantsNotActiveOrUnconfirmed', label: 'Grants not active or not confirmed' },
 { field: 'legacyDependentSystemNames', label: 'Legacy dependent-system names' },
];

/** "fourth_party" / "fourthParty" -> "Fourth party", for record/target types. */
function typeLabel(rawType: string): string {
 const words = rawType
 .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
 .replace(/[_-]+/g, ' ')
 .trim()
 .toLowerCase();
 return words.length === 0 ? rawType : words.charAt(0).toUpperCase() + words.slice(1);
}

/**
 * Detail link for an affected record, where the destination workspace
 * actually consumes an id parameter (vendors: vendorId, arrangements:
 * arrangementId, internal systems: systemId). Fourth parties and access
 * grants take no record id, so those link to the workspace only. Unknown
 * record types get no link rather than a guessed destination.
 */
function effectDestination(
 effect: ApiSimulatorEffect,
): { view: ViewKey; params?: NavParams } | null {
 switch (effect.recordType.toLowerCase().replace(/[^a-z]/g, '')) {
 case 'vendor':
 return { view: 'vendors', params: { vendorId: effect.recordId, vendorName: effect.recordName } };
 case 'arrangement':
 return { view: 'arrangements', params: { arrangementId: effect.recordId } };
 case 'internalsystem':
 case 'system':
 return { view: 'internal-systems', params: { systemId: effect.recordId } };
 case 'fourthparty':
 case 'relationship':
 case 'association':
 case 'vendorrelationship':
 case 'arrangementassociation':
 return { view: 'fourth-parties' };
 case 'accessgrant':
 case 'grant':
 return { view: 'access-grants' };
 case 'dependency':
 return { view: 'dependencies' };
 default:
 return null;
 }
}

function HypotheticalBanner() {
 return (
 <Card className="p-4 mb-4 border-status-warning" role="note">
 <p className="text-sm text-text-primary m-0 flex items-start gap-2">
 <FlaskConical aria-hidden="true" size={16} strokeWidth={1.5} className="mt-0.5 shrink-0" />
 <span>
 <span className="font-semibold">Hypothetical preview only.</span>{' '}
 Nothing here is changed, saved or applied. Running a preview does not alter any record,
 and leaving or refreshing this page leaves nothing behind.
 </span>
 </p>
 </Card>
 );
}

function CountsGrid({ counts }: { counts: ApiSimulatorCounts }) {
 return (
 <div className="grid grid-cols-2 md:grid-cols-4 gap-4">
 {COUNT_LABELS.map(({ field, label }) => (
 <div key={field}>
 <p className="text-lg font-semibold text-text-primary m-0">{counts[field]}</p>
 <p className="text-xs text-text-secondary m-0">{label}</p>
 </div>
 ))}
 </div>
 );
}

function EffectRow({ effect }: { effect: ApiSimulatorEffect }) {
 const destination = effectDestination(effect);
 return (
 <tr className="border-b border-border-subtle last:border-0 hover:bg-surface-hover/50 transition-colors align-top">
 <td className="px-5 py-3.5">
 {destination ? (
 <button
 type="button"
 className="font-medium text-text-primary underline-offset-2 hover:underline text-left"
 onClick={() => navigateTo(destination.view, destination.params)}
 >
 {effect.recordName}
 </button>
 ) : (
 <span className="font-medium text-text-primary">{effect.recordName}</span>
 )}
 <p className="text-xs text-text-secondary mt-0.5 m-0">{typeLabel(effect.recordType)}</p>
 </td>
 <td className="px-5 py-3.5 text-text-secondary whitespace-nowrap">
 {effect.before || '—'}{' '}
 <ArrowRight aria-hidden="true" size={12} strokeWidth={1.5} className="inline" />{' '}
 <span className="font-medium text-text-primary">{effect.after || '—'}</span>
 </td>
 <td className="px-5 py-3.5 text-text-secondary">{effect.explanation}</td>
 <td className="px-5 py-3.5 text-text-secondary">{effect.path || '—'}</td>
 </tr>
 );
}

function EffectsSection({
 title,
 description,
 effects,
}: {
 title: string;
 description: string;
 effects: ApiSimulatorEffect[];
}) {
 return (
 <div className="mt-6">
 <h3 className="text-sm font-semibold text-text-primary m-0">
 {title} ({effects.length})
 </h3>
 <p className="text-sm text-text-secondary mt-1 mb-3">{description}</p>
 {effects.length === 0 ? (
 <Card className="p-6">
 <p className="text-sm text-text-secondary m-0">
 No {title.toLowerCase()} in this preview (0). That is a statement about the recorded,
 confirmed relationships — not proof that nothing depends on this record.
 </p>
 </Card>
 ) : (
 <Card>
 <div className="overflow-x-auto">
 <table className="w-full text-sm">
 <thead>
 <tr className="border-b border-border-subtle text-left">
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Record</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Before → after</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Explanation</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Recorded path</th>
 </tr>
 </thead>
 <tbody>
 {effects.map((effect, index) => (
 <EffectRow
 key={`${effect.recordType}-${effect.recordId}-${index}`}
 effect={effect}
 />
 ))}
 </tbody>
 </table>
 </div>
 </Card>
 )}
 </div>
 );
}

interface PreviewError {
 code: string;
 status: number;
 message: string;
}

function previewErrorHeading(error: PreviewError): string {
 if (error.code === 'TARGET_INELIGIBLE') return 'That target is not eligible for this scenario';
 if (error.code === 'SIMULATION_BOUNDS_EXCEEDED') return 'This preview exceeds the simulation bounds';
 if (error.code === 'VALIDATION_FAILED') return 'The preview request was not valid';
 if (error.status === 404) return 'That target could not be found';
 if (error.status === 401 || error.status === 403) return 'You do not have permission to run this preview';
 return 'The preview could not be computed';
}

function formatGeneratedAt(generatedAt: string): string {
 const parsed = new Date(generatedAt);
 return Number.isNaN(parsed.getTime()) ? generatedAt : parsed.toLocaleString();
}

export function SimulatorWorkspace() {
 const [mode, setMode] = useState<'single' | 'compare' | 'packages'>('single');
 const [initialPackageId, setInitialPackageId] = useState<string | null>(null);
 const [scenarioTypes, setScenarioTypes] = useState<ApiScenarioType[] | null>(null);
 const [tenant, setTenant] = useState<TenantContext | null>(null);
 const [typesLoading, setTypesLoading] = useState(true);
 const [typesError, setTypesError] = useState<string | null>(null);
 const [selectedType, setSelectedType] = useState<string>('');
 const [targets, setTargets] = useState<ApiSimulatorTargets | null>(null);
 const [targetsLoading, setTargetsLoading] = useState(true);
 const [targetsError, setTargetsError] = useState<string | null>(null);
 const [selectedTargetId, setSelectedTargetId] = useState<string>('');
 const [newMateriality, setNewMateriality] = useState<string>('');
 const [preview, setPreview] = useState<ApiSimulatorPreview | null>(null);
 const [previewLoading, setPreviewLoading] = useState(false);
 const [previewError, setPreviewError] = useState<PreviewError | null>(null);
 const typesScopeRef = useRef<LatestRequestScope | null>(null);
 if (typesScopeRef.current === null) typesScopeRef.current = new LatestRequestScope();
 const targetsScopeRef = useRef<LatestRequestScope | null>(null);
 if (targetsScopeRef.current === null) targetsScopeRef.current = new LatestRequestScope();
 const previewScopeRef = useRef<LatestRequestScope | null>(null);
 if (previewScopeRef.current === null) previewScopeRef.current = new LatestRequestScope();

 const scenario = scenarioTypes?.find(candidate => candidate.type === selectedType) ?? null;

 const loadTypes = useCallback(async () => {
 const request = typesScopeRef.current!.begin();
 try {
 const result = await loadScenarioTypes(request.signal);
 if (!request.isLatest()) return;
 setScenarioTypes(result.scenarioTypes);
 setTenant(result.tenant);
 setTypesError(null);
 setSelectedType(previous => previous || result.scenarioTypes[0]?.type || '');
 } catch (error) {
 if (!request.isLatest()) return;
 setTypesError(apiErrorMessage(error));
 } finally {
 if (request.isLatest()) setTypesLoading(false);
 }
 }, []);

 useEffect(() => {
 void loadTypes();
 return () => typesScopeRef.current?.abort();
 }, [loadTypes]);

 const loadEligibleTargets = useCallback(async (scenarioType: string) => {
 const request = targetsScopeRef.current!.begin();
 try {
 const result = await loadTargets(scenarioType, request.signal);
 if (!request.isLatest()) return;
 setTargets(result);
 setTargetsError(null);
 } catch (error) {
 if (!request.isLatest()) return;
 setTargets(null);
 setTargetsError(apiErrorMessage(error));
 } finally {
 if (request.isLatest()) setTargetsLoading(false);
 }
 }, []);

 // Eligible targets follow the selected scenario; a new selection also
 // invalidates any preview computed for the previous inputs.
 useEffect(() => {
 if (!selectedType) return;
 void loadEligibleTargets(selectedType);
 return () => targetsScopeRef.current?.abort();
 }, [selectedType, loadEligibleTargets]);

 useEffect(() => () => previewScopeRef.current?.abort(), []);

 const clearPreview = () => {
 previewScopeRef.current?.abort();
 setPreview(null);
 setPreviewError(null);
 setPreviewLoading(false);
 };

 const chooseScenario = (scenarioType: string) => {
 setSelectedType(scenarioType);
 setTargetsLoading(true);
 setTargets(null);
 setTargetsError(null);
 setSelectedTargetId('');
 setNewMateriality('');
 clearPreview();
 };

 const chooseTarget = (targetId: string) => {
 setSelectedTargetId(targetId);
 clearPreview();
 };

 const chooseMateriality = (materiality: string) => {
 setNewMateriality(materiality);
 clearPreview();
 };

 const canRun = scenario !== null
 && selectedTargetId.length > 0
 && (!scenario.requiresMateriality || newMateriality.length > 0)
 && !previewLoading;

 const run = useCallback(async () => {
 if (!scenario || !selectedTargetId) return;
 if (scenario.requiresMateriality && !newMateriality) return;
 const request = previewScopeRef.current!.begin();
 setPreviewLoading(true);
 setPreview(null);
 setPreviewError(null);
 try {
 const result = await runPreview(
 {
 scenarioType: scenario.type,
 targetId: selectedTargetId,
 newMateriality: scenario.requiresMateriality ? newMateriality : null,
 },
 request.signal,
 );
 if (!request.isLatest()) return;
 setPreview(result);
 } catch (error) {
 if (!request.isLatest()) return;
 setPreviewError({
 code: apiErrorCode(error),
 status: apiErrorStatus(error),
 message: apiErrorMessage(error),
 });
 } finally {
 if (request.isLatest()) setPreviewLoading(false);
 }
 }, [scenario, selectedTargetId, newMateriality]);

 const distributionRows = preview === null ? [] : (() => {
 const before = new Map(
 preview.materialityDistributionBefore.map(entry => [entry.materiality, entry.arrangements]),
 );
 const after = new Map(
 preview.materialityDistributionAfter.map(entry => [entry.materiality, entry.arrangements]),
 );
 const materialities = [...before.keys(), ...[...after.keys()].filter(key => !before.has(key))];
 return materialities.map(materiality => ({
 materiality,
 before: before.get(materiality) ?? 0,
 after: after.get(materiality) ?? 0,
 }));
 })();

 return (
 <div>
 <div className="flex flex-wrap items-start justify-between gap-4 mb-6">
 <div>
 <SectionLabel>Intelligence</SectionLabel>
 <h1 className="text-xl font-semibold text-text-primary tracking-tight m-0">Risk Simulator</h1>
 <p className="text-sm text-text-secondary mt-1 m-0 max-w-xl">
 Preview what the recorded, confirmed relationships would look like under one hypothetical
 change — a vendor or fourth party unavailable, a grant no longer in place, or an
 arrangement&apos;s recorded materiality different. Counts and recorded paths only.
 {tenant && <> Showing live data for <span className="font-medium text-text-primary">{tenant.tenantName}</span>.</>}
 </p>
 </div>
 </div>

 <HypotheticalBanner />

 {typesLoading && scenarioTypes === null && <TableSkeleton rows={4} cols={3} />}

 {!typesLoading && typesError && scenarioTypes === null && (
 <Card className="p-6" role="alert">
 <h2 className="text-sm font-semibold text-text-primary m-0">Scenarios could not be loaded</h2>
 <p className="text-sm text-text-secondary mt-1">{typesError}</p>
 <Button type="button" variant="outline" size="sm" className="mt-4" onClick={() => { setTypesLoading(true); void loadTypes(); }}>
 Try again
 </Button>
 </Card>
 )}

 {scenarioTypes !== null && scenarioTypes.length === 0 && (
 <EmptyState
 icon={FlaskConical}
 title="No scenarios are available"
 description="The backend returned no scenario types for this tenant, so there is nothing to preview yet."
 whatItIs="The Risk Simulator previews one hypothetical change against confirmed, active records and reports the recorded effects as counts and paths."
 whyItsEmpty="No scenario types were returned. Nothing is pre-filled or simulated locally."
 />
 )}

 {scenarioTypes !== null && scenarioTypes.length > 0 && (
 <div className="flex flex-wrap gap-3 mb-4" role="group" aria-label="Simulator mode">
 <Button
 type="button"
 variant={mode === 'single' ? 'primary' : 'outline'}
 size="sm"
 aria-pressed={mode === 'single'}
 onClick={() => setMode('single')}
 >
 Single preview
 </Button>
 <Button
 type="button"
 variant={mode === 'compare' ? 'primary' : 'outline'}
 size="sm"
 aria-pressed={mode === 'compare'}
 onClick={() => setMode('compare')}
 >
 Compare scenarios
 </Button>
 <Button
 type="button"
 variant={mode === 'packages' ? 'primary' : 'outline'}
 size="sm"
 aria-pressed={mode === 'packages'}
 onClick={() => setMode('packages')}
 >
 Decision packages
 </Button>
 </div>
 )}

 {scenarioTypes !== null && scenarioTypes.length > 0 && mode === 'compare' && (
 <ScenarioComparison
 scenarioTypes={scenarioTypes}
 onPackageCreated={packageId => {
 setInitialPackageId(packageId);
 setMode('packages');
 }}
 />
 )}

 {mode === 'packages' && (
 <ScenarioDecisionPackages initialPackageId={initialPackageId} />
 )}

 {scenarioTypes !== null && scenarioTypes.length > 0 && mode === 'single' && (
 <>
 <Card className="p-6">
 <div className="grid gap-5 md:grid-cols-2">
 <div>
 <label htmlFor="simulator-scenario" className="block text-sm font-semibold text-text-primary mb-2">
 1. Choose a scenario
 </label>
 <select
 id="simulator-scenario"
 className={selectCls}
 value={selectedType}
 onChange={e => chooseScenario(e.target.value)}
 >
 {scenarioTypes.map(candidate => (
 <option key={candidate.type} value={candidate.type}>
 {candidate.label}
 </option>
 ))}
 </select>
 {scenario && (
 <p className="text-sm text-text-secondary mt-2 mb-0">
 {scenario.description}{' '}
 <span className="text-text-tertiary">Target: {typeLabel(scenario.targetType)}.</span>
 </p>
 )}
 </div>

 <div>
 <label htmlFor="simulator-target" className="block text-sm font-semibold text-text-primary mb-2">
 2. Choose an eligible target
 </label>
 <select
 id="simulator-target"
 className={selectCls}
 value={selectedTargetId}
 disabled={targetsLoading || targets === null || targets.targets.length === 0}
 onChange={e => chooseTarget(e.target.value)}
 >
 <option value="">
 {targetsLoading ? 'Loading eligible targets…' : 'Select an eligible target…'}
 </option>
 {targets?.targets.map(target => (
 <option key={target.id} value={target.id}>
 {target.detail ? `${target.name} — ${target.detail}` : target.name}
 </option>
 ))}
 </select>
 {targets && !targetsLoading && (
 <p className="text-sm text-text-secondary mt-2 mb-0">
 {targets.totalTargets} eligible target(s) for this scenario
 {targets.truncated && (
 <> — showing the first {targets.targets.length}; more eligible targets exist than are listed here</>
 )}.
 </p>
 )}
 </div>

 {scenario?.requiresMateriality && (
 <div>
 <label htmlFor="simulator-materiality" className="block text-sm font-semibold text-text-primary mb-2">
 3. Choose the hypothetical new materiality
 </label>
 <select
 id="simulator-materiality"
 className={selectCls}
 value={newMateriality}
 onChange={e => chooseMateriality(e.target.value)}
 >
 <option value="">Select a materiality…</option>
 {scenario.materialityOptions.map(option => (
 <option key={option} value={option}>
 {option}
 </option>
 ))}
 </select>
 <p className="text-sm text-text-secondary mt-2 mb-0">
 This is the firm&apos;s recorded determination in the hypothetical only — the recorded
 materiality itself is not changed.
 </p>
 </div>
 )}
 </div>

 {targetsError && (
 <div className="mt-5" role="alert">
 <p className="text-sm text-text-secondary m-0">
 Eligible targets could not be loaded: {targetsError}
 </p>
 <Button
 type="button"
 variant="outline"
 size="sm"
 className="mt-3"
 onClick={() => { if (selectedType) { setTargetsLoading(true); void loadEligibleTargets(selectedType); } }}
 >
 Try again
 </Button>
 </div>
 )}

 {targets !== null && !targetsLoading && targets.targets.length === 0 && (
 <div className="mt-5">
 <EmptyState
 icon={FlaskConical}
 title="No eligible targets for this scenario"
 description="No confirmed, active record can be the target of this scenario yet, so there is nothing to preview."
 whatItIs="Only confirmed, active records are eligible targets; unverified, revoked, ended or inactive records are excluded."
 whyItsEmpty="This tenant has no eligible target of the required kind recorded. Add and confirm the underlying records first — nothing is simulated from demo data."
 />
 </div>
 )}

 <div className="mt-6">
 <h2 className="text-sm font-semibold text-text-primary m-0">Assumptions</h2>
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 <li>Only confirmed, active records are included; unverified, revoked, ended or inactive records are excluded and counted separately in the result.</li>
 <li>Legacy name-only dependent-system names are not treated as confirmed fourth parties.</li>
 <li>A fourth party is never shown as reaching an internal system directly; vendor-associated systems stay vendor context.</li>
 <li>The preview is computed from the records as they stand now, is not saved, and changes nothing.</li>
 </ul>
 </div>

 <div className="flex flex-wrap items-center gap-3 mt-6">
 <Button
 type="button"
 variant="primary"
 size="md"
 disabled={!canRun}
 isLoading={previewLoading}
 onClick={() => void run()}
 >
 <Eye aria-hidden="true" size={14} strokeWidth={1.5} className="mr-2" />
 Run preview
 </Button>
 <p className="text-xs text-text-secondary m-0">
 Changing any input clears the previous preview. Run it again to preview the new inputs.
 </p>
 </div>
 </Card>

 {previewLoading && (
 <Card className="p-6 mt-4" role="status">
 <p className="text-sm text-text-secondary m-0">
 Computing the hypothetical preview from confirmed, active records…
 </p>
 </Card>
 )}

 {previewError && !previewLoading && (
 <Card className="p-6 mt-4 border-status-warning" role="alert">
 <h2 className="text-sm font-semibold text-text-primary m-0">
 {previewErrorHeading(previewError)}
 </h2>
 <p className="text-sm text-text-secondary mt-1">{previewError.message}</p>
 <p className="text-sm text-text-secondary mt-1">
 No preview was produced and nothing was changed.
 {previewError.code === 'TARGET_INELIGIBLE' && (
 <> The target may have been confirmed, ended or otherwise changed since the list loaded — reload the eligible targets and choose again.</>
 )}
 {previewError.code === 'SIMULATION_BOUNDS_EXCEEDED' && (
 <> The recorded relationships behind this target are larger than one preview may cover; it was refused rather than truncated.</>
 )}
 </p>
 <div className="flex flex-wrap gap-3 mt-4">
 <Button type="button" variant="outline" size="sm" onClick={() => void run()}>
 Run preview again
 </Button>
 {selectedType && (
 <Button
 type="button"
 variant="outline"
 size="sm"
 onClick={() => {
 setSelectedTargetId('');
 setTargetsLoading(true);
 clearPreview();
 void loadEligibleTargets(selectedType);
 }}
 >
 Reload eligible targets
 </Button>
 )}
 </div>
 </Card>
 )}

 {preview && !previewLoading && (
 <div className="mt-6">
 <HypotheticalBanner />

 <div className="flex flex-wrap items-center gap-3 mb-3">
 <h2 className="text-base font-semibold text-text-primary m-0">
 Preview: {preview.targetName}
 </h2>
 {preview.completeness.complete ? (
 <StatusBadge status="success" label="Complete preview" />
 ) : (
 <StatusBadge status="warning" label="Incomplete preview" />
 )}
 <span className="text-sm text-text-secondary">
 Generated {formatGeneratedAt(preview.generatedAt)}
 </span>
 <Button
 type="button"
 variant="outline"
 size="sm"
 className="ml-auto"
 onClick={() => void run()}
 >
 Run preview again
 </Button>
 </div>

 <Card className="p-6">
 <p className="text-sm font-medium text-text-primary m-0">{preview.hypotheticalStatement}</p>
 {preview.assumptions.length > 0 && (
 <>
 <h3 className="text-sm font-semibold text-text-primary mt-5 mb-2">Assumptions used</h3>
 <ul className="text-sm text-text-secondary m-0 pl-5">
 {preview.assumptions.map((assumption, index) => (
 <li key={index}>{assumption}</li>
 ))}
 </ul>
 </>
 )}
 </Card>

 {!preview.completeness.complete && (
 <Card className="p-4 mt-4 border-status-warning" role="alert">
 <p className="text-sm text-text-primary m-0">
 <span className="font-semibold">This preview is incomplete.</span>{' '}
 It must not be read as the full recorded effect of the hypothetical change.
 </p>
 </Card>
 )}
 {preview.completeness.limitations.length > 0 && (
 <Card className="p-4 mt-4">
 <h3 className="text-sm font-semibold text-text-primary m-0">Completeness and limitations</h3>
 <ul className="text-sm text-text-secondary mt-2 mb-0 pl-5">
 {preview.completeness.limitations.map((limitation, index) => (
 <li key={index}>{limitation}</li>
 ))}
 </ul>
 </Card>
 )}

 <Card className="p-6 mt-4">
 <h3 className="text-sm font-semibold text-text-primary m-0 mb-3">
 Starting counts (confirmed, active records)
 </h3>
 <CountsGrid counts={preview.startingCounts} />
 </Card>

 <div className="mt-6">
 <h3 className="text-sm font-semibold text-text-primary m-0 mb-3">Before / after counts</h3>
 {preview.beforeAfterCounts.length === 0 ? (
 <Card className="p-6">
 <p className="text-sm text-text-secondary m-0">
 No before/after counts were returned for this preview (0).
 </p>
 </Card>
 ) : (
 <Card>
 <div className="overflow-x-auto">
 <table className="w-full text-sm">
 <thead>
 <tr className="border-b border-border-subtle text-left">
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Count</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Before</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">After (hypothetical)</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Change</th>
 </tr>
 </thead>
 <tbody>
 {preview.beforeAfterCounts.map(row => (
 <tr key={row.label} className="border-b border-border-subtle last:border-0">
 <td className="px-5 py-3.5 font-medium text-text-primary">{row.label}</td>
 <td className="px-5 py-3.5 text-text-secondary">{row.before}</td>
 <td className="px-5 py-3.5 text-text-secondary">{row.after}</td>
 <td className="px-5 py-3.5 text-text-secondary">
 {row.after - row.before > 0 ? `+${row.after - row.before}` : row.after - row.before}
 </td>
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 </Card>
 )}
 </div>

 <div className="mt-6">
 <h3 className="text-sm font-semibold text-text-primary m-0 mb-3">
 Materiality distribution (arrangements)
 </h3>
 {distributionRows.length === 0 ? (
 <Card className="p-6">
 <p className="text-sm text-text-secondary m-0">
 No materiality distribution was recorded for this preview (0 arrangements in every
 materiality).
 </p>
 </Card>
 ) : (
 <Card>
 <div className="overflow-x-auto">
 <table className="w-full text-sm">
 <thead>
 <tr className="border-b border-border-subtle text-left">
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Materiality</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">Before</th>
 <th scope="col" className="px-5 py-3 text-xs font-semibold uppercase tracking-wider text-text-tertiary">After (hypothetical)</th>
 </tr>
 </thead>
 <tbody>
 {distributionRows.map(row => (
 <tr key={row.materiality} className="border-b border-border-subtle last:border-0">
 <td className="px-5 py-3.5 font-medium text-text-primary">{row.materiality}</td>
 <td className="px-5 py-3.5 text-text-secondary">{row.before}</td>
 <td className="px-5 py-3.5 text-text-secondary">{row.after}</td>
 </tr>
 ))}
 </tbody>
 </table>
 </div>
 </Card>
 )}
 </div>

 <EffectsSection
 title="Direct effects"
 description="Records the hypothetical change touches directly, with the recorded path from the target."
 effects={preview.directEffects}
 />
 <EffectsSection
 title="Downstream effects"
 description="Records affected only through a direct effect, kept separate so the chain stays traceable."
 effects={preview.downstreamEffects}
 />

 <Card className="p-6 mt-6">
 <h3 className="text-sm font-semibold text-text-primary m-0 mb-3">
 Unchanged counts
 </h3>
 <p className="text-sm text-text-secondary mt-0 mb-3">
 Recorded counts this hypothetical change does not touch.
 </p>
 <CountsGrid counts={preview.unchangedCounts} />
 </Card>

 <Card className="p-6 mt-4">
 <h3 className="text-sm font-semibold text-text-primary m-0 mb-3">
 Excluded from this preview
 </h3>
 <p className="text-sm text-text-secondary mt-0 mb-3">
 These records exist but are not confirmed and active, so they are counted here with the
 reason and never included in the effects above.
 </p>
 <div className="grid grid-cols-2 md:grid-cols-3 gap-4">
 {EXCLUDED_LABELS.map(({ field, label }) => (
 <div key={field}>
 <p className="text-lg font-semibold text-text-primary m-0">
 {preview.excluded[field]}
 </p>
 <p className="text-xs text-text-secondary m-0">{label}</p>
 </div>
 ))}
 </div>
 {preview.excluded.notes.length > 0 && (
 <ul className="text-sm text-text-secondary mt-4 mb-0 pl-5">
 {preview.excluded.notes.map((note, index) => (
 <li key={index}>{note}</li>
 ))}
 </ul>
 )}
 </Card>
 </div>
 )}
 </>
 )}
 </div>
 );
}
