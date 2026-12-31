// src/features/vendors/ControlAssuranceSection.tsx
// M3.57 — first frontend surface for risk inputs (M3.28–M3.30) and vendor
// control assurance (M3.32). Live records only: every value comes from the
// API, missing data is shown as missing (never defaulted), and no score,
// band or confidence is invented. Verification is independent — the server
// rejects self-verification and that error is surfaced honestly.
import { useCallback, useEffect, useMemo, useState } from 'react';
import { ShieldCheck, Plus, Link2, Unlink, BadgeCheck, XCircle, Clock3 } from 'lucide-react';
import { Button } from '../../shared/ui/core';
import { SectionHeading, StatusChip } from '../../shared/ui/ledger';
import { Panel, HeatStrip, type InteriorTone } from '../../shared/ui/interiors';
import { Dialog } from '../../shared/ui/Dialog';
import { showToast } from '../../shared/ui/toast';
import type {
 ApiControlAssessment, ApiEvidenceLink, ApiRiskInputs, ApiVendorControl,
 ControlDomain, RiskInputDimension,
} from './api';
import {
 loadAssurance, recordRiskInputOnApi, registerControlOnApi,
 listControlAssessmentsOnApi, recordControlAssessmentOnApi,
 verifyControlAssessmentOnApi, listRiskInputEvidenceOnApi,
 linkRiskInputEvidenceOnApi, unlinkRiskInputEvidenceOnApi,
 listControlEvidenceOnApi, linkControlEvidenceOnApi,
 unlinkControlEvidenceOnApi, apiErrorMessage, ownerLabel,
} from './service';

const DOMAINS: { key: ControlDomain; label: string; short: string }[] = [
 { key: 'GOVERNANCE_SECURITY_MANAGEMENT', label: 'Governance & security management', short: 'Governance' },
 { key: 'IDENTITY_ACCESS_MANAGEMENT', label: 'Identity & access management', short: 'Identity' },
 { key: 'DATA_PROTECTION_PRIVACY', label: 'Data protection & privacy', short: 'Data' },
 { key: 'VULNERABILITY_SECURITY_OPERATIONS', label: 'Vulnerability & security operations', short: 'SecOps' },
 { key: 'INCIDENT_RESPONSE_BREACH_MANAGEMENT', label: 'Incident response & breach management', short: 'Incident' },
 { key: 'BUSINESS_CONTINUITY_DISASTER_RECOVERY', label: 'Business continuity & disaster recovery', short: 'Continuity' },
 { key: 'SUBCONTRACTOR_FOURTH_PARTY_MANAGEMENT', label: 'Subcontractor & fourth-party management', short: 'Fourth-party' },
 { key: 'COMPLIANCE_INDEPENDENT_ASSURANCE', label: 'Compliance & independent assurance', short: 'Compliance' },
];

const DIMENSIONS: { key: RiskInputDimension; label: string; values: string[] }[] = [
 { key: 'DATA_ACCESSED', label: 'Data accessed', values: ['NONE', 'INTERNAL', 'CONFIDENTIAL', 'REGULATED'] },
 { key: 'BUSINESS_IMPACT', label: 'Business impact', values: ['LOW', 'MODERATE', 'HIGH', 'SEVERE'] },
 { key: 'SUBSTITUTABILITY', label: 'Substitutability', values: ['READILY_SUBSTITUTABLE', 'SUBSTITUTABLE_WITH_EFFORT', 'DIFFICULT', 'NO_ALTERNATIVE'] },
];

const IMPLEMENTATION = ['NOT_ASSESSED', 'NOT_IMPLEMENTED', 'PARTIALLY_IMPLEMENTED', 'IMPLEMENTED', 'NOT_APPLICABLE'];
const EFFECTIVENESS = ['NOT_ASSESSED', 'INEFFECTIVE', 'PARTIALLY_EFFECTIVE', 'EFFECTIVE', 'NOT_APPLICABLE'];

const human = (v: string | null | undefined) =>
 !v ? '—' : v.toLowerCase().replace(/_/g, ' ').replace(/^./, c => c.toUpperCase());

function chipTone(state: string): 'low' | 'moderate' | 'high' | 'neutral' {
 if (state === 'CURRENT' || state === 'COMPLETE' || state === 'RECORDED') return 'low';
 if (state === 'PENDING_VERIFICATION' || state === 'INCOMPLETE' || state === 'UNKNOWN') return 'moderate';
 if (state === 'EXPIRED' || state === 'REJECTED') return 'high';
 return 'neutral';
}
const inputCls = 'flex h-10 w-full rounded-full border border-border bg-surface px-4 py-1 text-sm shadow-sm transition-colors hover:border-border-strong';
const labelCls = 'block text-xs font-medium text-text-secondary mb-1.5';
const fmtDate = (iso: string | null) => (iso ? iso.slice(0, 10) : '—');
const daysUntil = (iso: string) => Math.ceil((new Date(`${iso}T00:00:00`).getTime() - Date.now()) / 86400000);

function EvidenceLinks({ links, canEdit, onLink, onUnlink }: {
 links: ApiEvidenceLink[] | null; canEdit: boolean;
 onLink: (evidenceRecordId: string) => Promise<void>; onUnlink: (linkId: string) => Promise<void>;
}) {
 const [recordId, setRecordId] = useState('');
 const [error, setError] = useState<string | null>(null);
 const [busy, setBusy] = useState(false);
 const act = async (fn: () => Promise<void>) => {
 setBusy(true); setError(null);
 try { await fn(); setRecordId(''); } catch (e) { setError(apiErrorMessage(e)); } finally { setBusy(false); }
 };
 return (
 <div className="mt-3 space-y-2">
 <p className="text-xs font-semibold text-text-secondary m-0 flex items-center gap-1.5"><Link2 size={14} /> Evidence citations</p>
 {links === null && <p className="text-xs text-text-tertiary m-0">Evidence links not loaded yet.</p>}
 {links !== null && links.length === 0 && (
 <p className="text-xs text-text-tertiary m-0">No evidence citation linked. Linking records association only — it establishes no confidence.</p>
 )}
 {(links ?? []).map(link => (
 <div key={link.id} className="vx-inset px-3 py-2 flex items-start justify-between gap-3">
 <div className="min-w-0">
 <p className="text-xs text-text-primary m-0 italic">“{link.quoteText}”</p>
 <p className="text-[11px] text-text-tertiary m-0 mt-0.5 font-mono">
 {link.pageNumber ? `p.${link.pageNumber} · ` : ''}record {link.evidenceRecordId.slice(0, 8)}… · {fmtDate(link.linkedAt)}
 </p>
 </div>
 {canEdit && (
 <button type="button" disabled={busy} onClick={() => act(() => onUnlink(link.id))}
 className="shrink-0 inline-flex items-center gap-1 text-xs font-semibold text-text-tertiary hover:text-risk-critical focus:outline-none focus:ring-2 focus:ring-info rounded px-1">
 <Unlink size={14} /> Unlink
 </button>
 )}
 </div>
 ))}
 {canEdit && (
 <div className="flex gap-2">
 <input aria-label="Evidence record ID" className={inputCls} value={recordId}
 onChange={e => setRecordId(e.target.value)} placeholder="Evidence record UUID (citation-verified)" />
 <Button variant="secondary" size="sm" disabled={busy || !recordId.trim()}
 onClick={() => act(() => onLink(recordId.trim()))}>Link</Button>
 </div>
 )}
 {error && <div role="alert" className="vx-panel vx-panel-danger px-3 py-2 text-sm text-risk-critical">{error}</div>}
 </div>
 );
}

export function ControlAssuranceSection({ vendorId, readOnly = false }: { vendorId: string; readOnly?: boolean }) {
 const [riskInputs, setRiskInputs] = useState<ApiRiskInputs | null>(null);
 const [controls, setControls] = useState<ApiVendorControl[] | null>(null);
 const [currentUserId, setCurrentUserId] = useState<string | null>(null);
 const [loadError, setLoadError] = useState<string | null>(null);
 const [selectedControlId, setSelectedControlId] = useState<string | null>(null);
 const [assessments, setAssessments] = useState<ApiControlAssessment[] | null>(null);
 const [evidence, setEvidence] = useState<Record<string, ApiEvidenceLink[]>>({});

 const [inputDialog, setInputDialog] = useState<RiskInputDimension | null>(null);
 const [inputForm, setInputForm] = useState({ state: 'ASSESSED', value: '', rationale: '', source: '' });
 const [controlDialog, setControlDialog] = useState(false);
 const [controlForm, setControlForm] = useState({ domain: DOMAINS[0].key as ControlDomain, name: '', description: '' });
 const [assessDialog, setAssessDialog] = useState(false);
 const [today] = useState(() => new Date().toISOString().slice(0, 10));
 const [assessForm, setAssessForm] = useState({
 implementation: 'IMPLEMENTED', implementationRationale: '', effectiveness: 'PARTIALLY_EFFECTIVE',
 effectivenessRationale: '', source: '', validFrom: today, validUntil: '',
 });
 const [verifyTarget, setVerifyTarget] = useState<ApiControlAssessment | null>(null);
 const [verifyForm, setVerifyForm] = useState({ decision: 'VERIFIED' as 'VERIFIED' | 'REJECTED', rationale: '' });
 const [formError, setFormError] = useState<string | null>(null);
 const [saving, setSaving] = useState(false);

 const reload = useCallback(async () => {
 const result = await loadAssurance(vendorId);
 setRiskInputs(result.riskInputs);
 setControls(result.controls);
 setCurrentUserId(result.tenant.userId);
 }, [vendorId]);

 useEffect(() => {
 let cancelled = false;
 (async () => {
 try { await reload(); } catch (e) { if (!cancelled) setLoadError(apiErrorMessage(e)); }
 })();
 return () => { cancelled = true; };
 }, [reload]);

 const selectedControl = useMemo(
 () => (controls ?? []).find(c => c.id === selectedControlId) ?? null, [controls, selectedControlId]);

 useEffect(() => {
 if (!selectedControlId) return;
 let cancelled = false;
 listControlAssessmentsOnApi(vendorId, selectedControlId)
 .then(list => { if (!cancelled) setAssessments(list); })
 .catch(e => { if (!cancelled) setLoadError(apiErrorMessage(e)); });
 return () => { cancelled = true; };
 }, [vendorId, selectedControlId, controls]);

 const loadEvidence = useCallback(async (key: string, fetcher: () => Promise<ApiEvidenceLink[]>) => {
 try { const links = await fetcher(); setEvidence(prev => ({ ...prev, [key]: links })); }
 catch { setEvidence(prev => ({ ...prev, [key]: [] })); }
 }, []);

 const submit = async (fn: () => Promise<void>, success: string, close: () => void) => {
 setSaving(true); setFormError(null);
 try { await fn(); close(); showToast(success, 'success'); await reload(); }
 catch (e) { setFormError(apiErrorMessage(e)); } finally { setSaving(false); }
 };

 const heatCells = DOMAINS.map(domain => {
 const inDomain = (controls ?? []).filter(c => c.domain === domain.key);
 const states = inDomain.map(c => c.latestAssessment?.derivedState);
 const tone: InteriorTone = states.includes('EXPIRED') || states.includes('REJECTED') ? 'bad'
 : states.includes('PENDING_VERIFICATION') ? 'warn'
 : states.length > 0 && states.every(s => s === 'CURRENT') ? 'ok' : 'none';
 return {
 label: domain.short, tone,
 title: `${domain.label}: ${inDomain.length} control(s)${states.length ? ` — ${states.map(human).join(', ')}` : ' — none registered'}`,
 };
 });

 const expiring = (controls ?? []).filter(c => {
 const latest = c.latestAssessment;
 return latest && latest.derivedState === 'CURRENT' && daysUntil(latest.validUntil) <= 30;
 });

 return (
 <div className="space-y-6">
 <section>
 <SectionHeading title="Risk inputs" actions={<StatusChip label={human(riskInputs?.inputStatus ?? 'Loading')} tone={chipTone(riskInputs?.inputStatus ?? '')} />} />
 <Panel kicker="Inherent risk inputs · qualitative only"
 description="Typed judgments recorded with rationale and provenance. Complete means all three dimensions are recorded — not low risk, and no score exists until the scoring model is approved.">
 {loadError && <div role="alert" className="vx-panel vx-panel-danger px-3 py-2 text-sm text-risk-critical mb-3">{loadError}</div>}
 {!riskInputs && !loadError && <p className="text-xs text-text-tertiary m-0">Loading risk inputs…</p>}
 <div className="grid grid-cols-1 md:grid-cols-3 gap-3">
 {DIMENSIONS.map(dim => {
 const current = riskInputs?.dimensions.find(d => d.dimension === dim.key);
 const key = `risk-${current?.assessmentId ?? dim.key}`;
 return (
 <div key={dim.key} className="vx-inset p-4">
 <div className="flex items-start justify-between gap-2">
 <p className="text-xs font-semibold text-text-secondary m-0">{dim.label}</p>
 {current && <StatusChip label={human(current.valueStatus)} tone={chipTone(current.valueStatus)} />}
 </div>
 <p className="font-display text-2xl font-bold tracking-tight text-text-primary m-0 mt-2">
 {current?.value ? human(current.value) : current?.valueStatus === 'UNKNOWN' ? 'Unknown' : 'Not assessed'}
 </p>
 {current?.rationale && <p className="text-xs text-text-secondary mt-1.5 m-0">{current.rationale}</p>}
 {current && current.historyCount > 0 && (
 <p className="text-[11px] text-text-tertiary mt-2 m-0 font-mono">
 {current.historyCount} record(s) · {ownerLabel(current.assessedByUserId)} · {fmtDate(current.assessedAt)}
 </p>
 )}
 {!readOnly && (
 <Button variant="secondary" size="sm" className="mt-3"
 onClick={() => { setInputForm({ state: 'ASSESSED', value: dim.values[0], rationale: '', source: '' }); setFormError(null); setInputDialog(dim.key); }}>
 Record assessment
 </Button>
 )}
 {current?.assessmentId && (
 <EvidenceLinks
 links={evidence[key] ?? null}
 canEdit={!readOnly}
 onLink={async id => { await linkRiskInputEvidenceOnApi(vendorId, current.assessmentId!, id); await loadEvidence(key, () => listRiskInputEvidenceOnApi(vendorId, current.assessmentId!)); }}
 onUnlink={async linkId => { await unlinkRiskInputEvidenceOnApi(vendorId, current.assessmentId!, linkId); await loadEvidence(key, () => listRiskInputEvidenceOnApi(vendorId, current.assessmentId!)); }}
 />
 )}
 {current?.assessmentId && evidence[key] === undefined && (
 <button type="button" className="mt-2 text-xs font-semibold text-accent hover:underline"
 onClick={() => loadEvidence(key, () => listRiskInputEvidenceOnApi(vendorId, current.assessmentId!))}>
 Show evidence links
 </button>
 )}
 </div>
 );
 })}
 </div>
 </Panel>
 </section>

 <section>
 <SectionHeading title="Control assurance" actions={!readOnly ? (
 <Button variant="primary" size="sm" onClick={() => { setFormError(null); setControlDialog(true); }}>
 <Plus size={16} className="mr-1.5" /> Register control
 </Button>) : undefined} />
 <Panel kicker="8 domains · implementation ≠ effectiveness"
 description="Each control is assessed on implementation and effectiveness separately, verified by a different member, and valid for at most 12 months. Current never means effective.">
 <HeatStrip cells={heatCells} ariaLabel="Control assurance coverage by domain" />
 {expiring.length > 0 && (
 <div role="alert" className="vx-panel vx-panel-warn px-3 py-2 text-sm mt-3 flex items-center gap-2">
 <Clock3 size={16} /> {expiring.length} verified assessment(s) expire within 30 days — record a superseding assessment before validity ends.
 </div>
 )}
 {controls === null && !loadError && <p className="text-xs text-text-tertiary mt-3 m-0">Loading controls…</p>}
 {controls !== null && controls.length === 0 && (
 <p className="text-sm text-text-secondary mt-3 m-0">No controls registered for this vendor yet. That is a gap in the record — not evidence the vendor has no controls.</p>
 )}
 <div className="mt-4 space-y-2">
 {(controls ?? []).map(control => {
 const latest = control.latestAssessment;
 const selected = control.id === selectedControlId;
 return (
 <div key={control.id} className={`vx-inset px-4 py-3 ${selected ? 'ring-2 ring-accent' : ''}`}>
 <button type="button" className="w-full text-left focus:outline-none focus:ring-2 focus:ring-info rounded"
 onClick={() => setSelectedControlId(selected ? null : control.id)} aria-expanded={selected}>
 <span className="flex flex-wrap items-center justify-between gap-2">
 <span>
 <span className="block text-sm font-semibold text-text-primary">{control.controlName}</span>
 <span className="block text-xs text-text-tertiary">{DOMAINS.find(d => d.key === control.domain)?.label} · {control.assessmentCount} assessment(s)</span>
 </span>
 {latest
 ? <StatusChip label={human(latest.derivedState)} tone={chipTone(latest.derivedState)} />
 : <StatusChip label="Not assessed" tone="neutral" />}
 </span>
 {latest && (
 <span className="block text-xs text-text-secondary mt-1.5">
 Implementation <strong>{human(latest.implementationStatus)}</strong> · Effectiveness <strong>{human(latest.effectivenessStatus)}</strong>
 {' '}· valid {latest.validFrom} → {latest.validUntil}
 {latest.derivedState === 'CURRENT' && daysUntil(latest.validUntil) <= 30 && (
 <span className="text-risk-critical font-semibold"> · expires in {Math.max(daysUntil(latest.validUntil), 0)}d</span>)}
 </span>
 )}
 </button>
 {selected && (
 <div className="mt-3 border-t border-border pt-3 space-y-3">
 <p className="text-xs text-text-secondary m-0">{control.controlDescription}</p>
 {!readOnly && (
 <Button variant="secondary" size="sm" onClick={() => { setFormError(null); setAssessDialog(true); }}>
 Record assessment
 </Button>
 )}
 {assessments === null && <p className="text-xs text-text-tertiary m-0">Loading assessment history…</p>}
 {(assessments ?? []).map(assessment => {
 const key = `control-${assessment.id}`;
 const pending = assessment.derivedState === 'PENDING_VERIFICATION';
 const mine = currentUserId !== null && assessment.assessedByUserId === currentUserId;
 return (
 <div key={assessment.id} className="vx-panel p-4">
 <div className="flex flex-wrap items-center justify-between gap-2">
 <p className="text-sm font-semibold text-text-primary m-0">
 {human(assessment.implementationStatus)} · {human(assessment.effectivenessStatus)}
 </p>
 <StatusChip label={human(assessment.derivedState)} tone={chipTone(assessment.derivedState)} />
 </div>
 <p className="text-xs text-text-secondary mt-1.5 m-0"><strong>Implementation:</strong> {assessment.implementationRationale}</p>
 <p className="text-xs text-text-secondary mt-1 m-0"><strong>Effectiveness:</strong> {assessment.effectivenessRationale}</p>
 <p className="text-[11px] text-text-tertiary mt-2 m-0 font-mono">
 valid {assessment.validFrom} → {assessment.validUntil} · {ownerLabel(assessment.assessedByUserId)} · {fmtDate(assessment.assessedAt)}
 {assessment.supersedesAssessmentId ? ' · supersedes earlier assessment' : ''}
 </p>
 {assessment.verificationDecision && (
 <p className="text-xs text-text-secondary mt-1.5 m-0 flex items-center gap-1.5">
 {assessment.verificationDecision === 'VERIFIED' ? <BadgeCheck size={14} /> : <XCircle size={14} />}
 {human(assessment.verificationDecision)} by {ownerLabel(assessment.verifiedByUserId)} — {assessment.verificationRationale}
 </p>
 )}
 {pending && !readOnly && (
 <div className="mt-3 flex flex-wrap items-center gap-2">
 <Button variant="primary" size="sm" disabled={mine}
 title={mine ? 'You assessed this control — a different member must verify it' : undefined}
 onClick={() => { setVerifyForm({ decision: 'VERIFIED', rationale: '' }); setFormError(null); setVerifyTarget(assessment); }}>
 <ShieldCheck size={16} className="mr-1.5" /> Verify / reject
 </Button>
 {mine && <span className="text-xs text-text-tertiary">You recorded this assessment — a different member must verify it.</span>}
 </div>
 )}
 <EvidenceLinks
 links={evidence[key] ?? null}
 canEdit={!readOnly && pending}
 onLink={async id => { await linkControlEvidenceOnApi(vendorId, control.id, assessment.id, id); await loadEvidence(key, () => listControlEvidenceOnApi(vendorId, control.id, assessment.id)); }}
 onUnlink={async linkId => { await unlinkControlEvidenceOnApi(vendorId, control.id, assessment.id, linkId); await loadEvidence(key, () => listControlEvidenceOnApi(vendorId, control.id, assessment.id)); }}
 />
 {evidence[key] === undefined && (
 <button type="button" className="mt-2 text-xs font-semibold text-accent hover:underline"
 onClick={() => loadEvidence(key, () => listControlEvidenceOnApi(vendorId, control.id, assessment.id))}>
 Show evidence links
 </button>
 )}
 </div>
 );
 })}
 </div>
 )}
 </div>
 );
 })}
 </div>
 </Panel>
 </section>

 <Dialog open={inputDialog !== null} onClose={() => setInputDialog(null)} title="Record risk input" maxWidth="max-w-lg">
 <div className="p-6 space-y-4">
 <h2 className="text-base font-semibold text-text-primary m-0">
 {DIMENSIONS.find(d => d.key === inputDialog)?.label}
 </h2>
 <div>
 <label className={labelCls} htmlFor="ri-state">Assessment state</label>
 <select id="ri-state" className={inputCls} value={inputForm.state}
 onChange={e => setInputForm(f => ({ ...f, state: e.target.value }))}>
 <option value="ASSESSED">Assessed — typed value known</option>
 <option value="UNKNOWN">Unknown — explicitly not known</option>
 </select>
 </div>
 {inputForm.state === 'ASSESSED' && (
 <div>
 <label className={labelCls} htmlFor="ri-value">Value</label>
 <select id="ri-value" className={inputCls} value={inputForm.value}
 onChange={e => setInputForm(f => ({ ...f, value: e.target.value }))}>
 {(DIMENSIONS.find(d => d.key === inputDialog)?.values ?? []).map(v => (
 <option key={v} value={v}>{human(v)}</option>))}
 </select>
 </div>
 )}
 <div>
 <label className={labelCls} htmlFor="ri-rationale">Rationale (required)</label>
 <textarea id="ri-rationale" className={inputCls} rows={3} value={inputForm.rationale}
 onChange={e => setInputForm(f => ({ ...f, rationale: e.target.value }))} />
 </div>
 <div>
 <label className={labelCls} htmlFor="ri-source">Source (optional)</label>
 <input id="ri-source" className={inputCls} value={inputForm.source}
 onChange={e => setInputForm(f => ({ ...f, source: e.target.value }))} placeholder="e.g. DPA dated 2026-11-02" />
 </div>
 {formError && <div role="alert" className="vx-panel vx-panel-danger px-3 py-2 text-sm text-risk-critical">{formError}</div>}
 <div className="flex justify-end gap-2">
 <Button variant="secondary" size="sm" onClick={() => setInputDialog(null)}>Cancel</Button>
 <Button variant="primary" size="sm" disabled={saving || !inputForm.rationale.trim() || !inputDialog}
 onClick={() => inputDialog && submit(async () => {
 setRiskInputs(await recordRiskInputOnApi(vendorId, {
 dimension: inputDialog,
 assessmentState: inputForm.state as 'ASSESSED' | 'UNKNOWN',
 value: inputForm.state === 'ASSESSED' ? inputForm.value : null,
 rationale: inputForm.rationale.trim(),
 sourceDescription: inputForm.source.trim() || null,
 }));
 }, 'Risk input recorded', () => setInputDialog(null))}>
 {saving ? 'Saving…' : 'Record'}
 </Button>
 </div>
 </div>
 </Dialog>

 <Dialog open={controlDialog} onClose={() => setControlDialog(false)} title="Register control" maxWidth="max-w-lg">
 <div className="p-6 space-y-4">
 <h2 className="text-base font-semibold text-text-primary m-0">Register a vendor control</h2>
 <p className="text-xs text-text-secondary m-0">Registration records that the control was identified — not that it is implemented or effective.</p>
 <div>
 <label className={labelCls} htmlFor="ctl-domain">Domain</label>
 <select id="ctl-domain" className={inputCls} value={controlForm.domain}
 onChange={e => setControlForm(f => ({ ...f, domain: e.target.value as ControlDomain }))}>
 {DOMAINS.map(d => <option key={d.key} value={d.key}>{d.label}</option>)}
 </select>
 </div>
 <div>
 <label className={labelCls} htmlFor="ctl-name">Control name</label>
 <input id="ctl-name" className={inputCls} value={controlForm.name}
 onChange={e => setControlForm(f => ({ ...f, name: e.target.value }))} placeholder="e.g. MFA enforced for admin access" />
 </div>
 <div>
 <label className={labelCls} htmlFor="ctl-desc">Description</label>
 <textarea id="ctl-desc" className={inputCls} rows={3} value={controlForm.description}
 onChange={e => setControlForm(f => ({ ...f, description: e.target.value }))} />
 </div>
 {formError && <div role="alert" className="vx-panel vx-panel-danger px-3 py-2 text-sm text-risk-critical">{formError}</div>}
 <div className="flex justify-end gap-2">
 <Button variant="secondary" size="sm" onClick={() => setControlDialog(false)}>Cancel</Button>
 <Button variant="primary" size="sm" disabled={saving || !controlForm.name.trim() || !controlForm.description.trim()}
 onClick={() => submit(async () => {
 await registerControlOnApi(vendorId, {
 domain: controlForm.domain, controlName: controlForm.name.trim(),
 controlDescription: controlForm.description.trim(),
 });
 }, 'Control registered', () => setControlDialog(false))}>
 {saving ? 'Saving…' : 'Register'}
 </Button>
 </div>
 </div>
 </Dialog>

 <Dialog open={assessDialog} onClose={() => setAssessDialog(false)} title="Record control assessment" maxWidth="max-w-lg">
 <div className="p-6 space-y-4">
 <h2 className="text-base font-semibold text-text-primary m-0">Assess {selectedControl?.controlName}</h2>
 <p className="text-xs text-text-secondary m-0">Starts pending verification — a different member must verify. Validity at most 12 months.</p>
 <div className="grid grid-cols-2 gap-3">
 <div>
 <label className={labelCls} htmlFor="ca-impl">Implementation</label>
 <select id="ca-impl" className={inputCls} value={assessForm.implementation}
 onChange={e => setAssessForm(f => ({ ...f, implementation: e.target.value }))}>
 {IMPLEMENTATION.map(v => <option key={v} value={v}>{human(v)}</option>)}
 </select>
 </div>
 <div>
 <label className={labelCls} htmlFor="ca-eff">Effectiveness</label>
 <select id="ca-eff" className={inputCls} value={assessForm.effectiveness}
 onChange={e => setAssessForm(f => ({ ...f, effectiveness: e.target.value }))}>
 {EFFECTIVENESS.map(v => <option key={v} value={v}>{human(v)}</option>)}
 </select>
 </div>
 </div>
 <div>
 <label className={labelCls} htmlFor="ca-impl-r">Implementation rationale</label>
 <textarea id="ca-impl-r" className={inputCls} rows={2} value={assessForm.implementationRationale}
 onChange={e => setAssessForm(f => ({ ...f, implementationRationale: e.target.value }))} />
 </div>
 <div>
 <label className={labelCls} htmlFor="ca-eff-r">Effectiveness rationale</label>
 <textarea id="ca-eff-r" className={inputCls} rows={2} value={assessForm.effectivenessRationale}
 onChange={e => setAssessForm(f => ({ ...f, effectivenessRationale: e.target.value }))} />
 </div>
 <div className="grid grid-cols-2 gap-3">
 <div>
 <label className={labelCls} htmlFor="ca-from">Valid from</label>
 <input id="ca-from" type="date" className={inputCls} value={assessForm.validFrom}
 onChange={e => setAssessForm(f => ({ ...f, validFrom: e.target.value }))} />
 </div>
 <div>
 <label className={labelCls} htmlFor="ca-until">Valid until</label>
 <input id="ca-until" type="date" className={inputCls} value={assessForm.validUntil}
 onChange={e => setAssessForm(f => ({ ...f, validUntil: e.target.value }))} />
 </div>
 </div>
 <div>
 <label className={labelCls} htmlFor="ca-source">Source (optional)</label>
 <input id="ca-source" className={inputCls} value={assessForm.source}
 onChange={e => setAssessForm(f => ({ ...f, source: e.target.value }))} />
 </div>
 {formError && <div role="alert" className="vx-panel vx-panel-danger px-3 py-2 text-sm text-risk-critical">{formError}</div>}
 <div className="flex justify-end gap-2">
 <Button variant="secondary" size="sm" onClick={() => setAssessDialog(false)}>Cancel</Button>
 <Button variant="primary" size="sm"
 disabled={saving || !selectedControl || !assessForm.implementationRationale.trim() || !assessForm.effectivenessRationale.trim() || !assessForm.validFrom || !assessForm.validUntil}
 onClick={() => selectedControl && submit(async () => {
 await recordControlAssessmentOnApi(vendorId, selectedControl.id, {
 implementationStatus: assessForm.implementation,
 implementationRationale: assessForm.implementationRationale.trim(),
 effectivenessStatus: assessForm.effectiveness,
 effectivenessRationale: assessForm.effectivenessRationale.trim(),
 sourceDescription: assessForm.source.trim() || null,
 validFrom: assessForm.validFrom, validUntil: assessForm.validUntil,
 supersedesAssessmentId: selectedControl.latestAssessment?.assessmentId ?? null,
 });
 }, 'Assessment recorded — pending verification', () => setAssessDialog(false))}>
 {saving ? 'Saving…' : 'Record assessment'}
 </Button>
 </div>
 </div>
 </Dialog>

 <Dialog open={verifyTarget !== null} onClose={() => setVerifyTarget(null)} title="Verify assessment" maxWidth="max-w-md">
 <div className="p-6 space-y-4">
 <h2 className="text-base font-semibold text-text-primary m-0">Independent verification</h2>
 <p className="text-xs text-text-secondary m-0">
 Verified means a second member reviewed the assessment and its basis — not a technical test or certification.
 Rejection is terminal; correction needs a new superseding assessment.
 </p>
 <div>
 <label className={labelCls} htmlFor="vf-decision">Decision</label>
 <select id="vf-decision" className={inputCls} value={verifyForm.decision}
 onChange={e => setVerifyForm(f => ({ ...f, decision: e.target.value as 'VERIFIED' | 'REJECTED' }))}>
 <option value="VERIFIED">Verified</option>
 <option value="REJECTED">Rejected</option>
 </select>
 </div>
 <div>
 <label className={labelCls} htmlFor="vf-rationale">Rationale (required)</label>
 <textarea id="vf-rationale" className={inputCls} rows={3} value={verifyForm.rationale}
 onChange={e => setVerifyForm(f => ({ ...f, rationale: e.target.value }))} />
 </div>
 {formError && <div role="alert" className="vx-panel vx-panel-danger px-3 py-2 text-sm text-risk-critical">{formError}</div>}
 <div className="flex justify-end gap-2">
 <Button variant="secondary" size="sm" onClick={() => setVerifyTarget(null)}>Cancel</Button>
 <Button variant="primary" size="sm" disabled={saving || !verifyTarget || !selectedControl || !verifyForm.rationale.trim()}
 onClick={() => verifyTarget && selectedControl && submit(async () => {
 await verifyControlAssessmentOnApi(vendorId, selectedControl.id, verifyTarget.id, verifyForm.decision, verifyForm.rationale.trim());
 }, `Assessment ${verifyForm.decision.toLowerCase()}`, () => setVerifyTarget(null))}>
 {saving ? 'Saving…' : 'Record decision'}
 </Button>
 </div>
 </div>
 </Dialog>
 </div>
 );
}

/** Demo registry vendors have no live assurance records — say so plainly. */
export function DemoAssuranceNote() {
 return (
 <section>
 <SectionHeading title="Control assurance" actions={<StatusChip label="Demo data" tone="moderate" />} />
 <Panel kicker="8 domains · live workspace feature"
 description="Risk inputs and control assurance are recorded against live vendor records with independent verification. This demo vendor has no live records, so nothing is shown rather than invented.">
 <HeatStrip
 ariaLabel="Control assurance domains — no live records in demo"
 cells={DOMAINS.map(d => ({ label: d.short, tone: 'none' as InteriorTone, title: `${d.label}: no live record (demo)` }))}
 />
 </Panel>
 </section>
 );
}
