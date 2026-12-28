# Validexia Risk Scoring Contract

**Version:** 1.0 | **Date:** 2026-10-09 | **Status:** Design note. This document defines the
scoring semantics used by the web interface. The backend does not currently emit risk
scores; how backend scoring will be produced and reconciled with these semantics is an
open design decision.

## The critical rule

> **In the Validexia interface, a HIGHER score means HIGHER risk.**
> Scale: 0–100. A vendor scoring 92 is riskier than one scoring 18.

Some scoring systems use the opposite convention (for example, a 0–1000 scale where a
higher number means safer). Any future backend score must be reconciled with the rule
above before it is displayed: wiring an inverted score into the interface would show
safe vendors as critical and critical vendors as safe.

## Score definitions

| Score | Meaning | Range |
|---|---|---|
| **Inherent risk** | Danger BEFORE any controls/mitigations. Based on data accessed, business criticality, substitutability. | 0–100, higher = riskier |
| **Residual risk** | Danger AFTER controls, contracts, and monitoring are applied. This is the primary displayed score. | 0–100, higher = riskier |
| **Portfolio health** | `100 − Σ penalties`. Higher = healthier portfolio. | 0–100, higher = healthier |

## Risk bands (residual risk)

| Band | Range | Color |
|---|---|---|
| Critical | 80–100 | Red |
| High | 60–79 | Orange |
| Moderate | 30–59 | Yellow |
| Low | 0–29 | Green |

## Inherent vs residual relationship

- `inherentRisk >= residualRisk` should always hold. Controls reduce risk, never increase it.
- A large gap (inherent 95 → residual 40) means controls are working.
- A small gap (inherent 90 → residual 88) means the vendor is dangerous AND poorly controlled — highest priority.

## Evidence confidence

Evidence does not change the risk score directly. Instead:
- Missing/expired evidence adds a **penalty kicker** to portfolio health (+5 per missing).
- Evidence confidence (High/Medium/Low) is displayed alongside the score as a qualifier.
- A high risk score with low evidence confidence = "we think it's bad but we're not sure" — needs assessment, not action.

## What the backend must provide

Before integration, the backend must confirm in writing:
1. Score direction (higher = safer or riskier?)
2. Scale (0–100? 0–1000? A–F?)
3. Whether it provides inherent, residual, or a single blended score
4. Score version/model (for audit trail: "which model produced this number?")
5. How often scores recompute and what triggers recomputation

---

## M3.27 addendum — reconciliation status (2026-12-24)

The v1.0 text above is retained as history. As of M3.27 (baseline `c938229`), the five
distinctions that matter are:

- **Written contract:** this document — direction (higher = riskier), inherent/residual/
  portfolio-health definitions, bands 80/60/30, evidence kicker, confidence as qualifier.
  It is a design note, not a description of running behavior.
- **Frontend behavior:** `PortfolioPulse` computes health from the demo vendor list with
  unapproved constants (penalties 12/7/3/0, tier weights 1.5/1/0.5, +5 missing evidence,
  health bands 80/50) that do not appear in this contract. Demo vendors carry hand-authored
  scores; live vendors have none and render "Not assessed". UI is parked by the founder;
  M3.27 changes no frontend code.
- **Backend behavior:** no score column, function, or endpoint exists. Reporting declares
  `overall_risk_score` UNAVAILABLE. `ScoringContractTest` regression-guards this absence.
- **Approved but unimplemented:** nothing. No formula, weight, threshold, or penalty table
  has founder approval yet.
- **Unresolved:** inherent inputs (data sensitivity and substitutability do not exist as
  data), residual control semantics, portfolio population/normalization, evidence expiry
  (unrepresentable today), confidence (no data), versioning, recalculation triggers, grades,
  and missing-data handling.

Evidence and the decision gate: `docs/scoring/M3.27-scoring-input-inventory.md`,
`docs/scoring/M3.27-scoring-capability-matrix.md`,
`docs/scoring/M3.27-founder-decisions.md`,
`docs/scoring/M3.27-scoring-architecture-proposal.md`.
No scoring implementation may proceed until the founder decisions recorded there are made.

## M3.29 note (2026-12-26)

Typed qualitative inherent-risk inputs now exist (V34, founder-approved scales:
data NONE/INTERNAL/CONFIDENTIAL/REGULATED, impact LOW/MODERATE/HIGH/SEVERE,
substitutability READILY_SUBSTITUTABLE/SUBSTITUTABLE_WITH_EFFORT/DIFFICULT/
NO_ALTERNATIVE — see `docs/scoring/M3.29-typed-risk-dimension-values.md`).
**Scoring remains unimplemented:** no formula, weight, numeric mapping, or score
endpoint has been approved or built. This contract's history above is unchanged.

## M3.30 note (2026-12-26)

Risk input assessments can now bind to existing evidence citations (V35):
the stored quotation is re-verified against the stored page text before
linking, with tenant-safe, auditable link history — see
`docs/scoring/M3.30-risk-input-evidence-binding.md`. A link establishes
association only, not correctness, sufficiency, currency, or confidence.
**Scoring remains unimplemented:** no formula, weight, numeric mapping,
confidence value, or score endpoint has been approved or built.

## M3.51 note (2026-12-28)

A complete scoring model is now **proposed** in
`docs/scoring/M3.51-scoring-model-design.md` (inherent points from the typed
dimensions, itemized residual with verified-current control credit and capped
adverse-state add-backs, separate evidence confidence, explicit portfolio-health
population/coverage, immutable snapshots, on-demand recalculation), with worked
examples and founder decisions D1–D8 alongside it. **The proposal is not
approved and not implemented:** no formula, weight, or threshold in it may be
described as live behavior, and the backend still emits no scores. Implementation
starts only after founder approval of D1–D8, beginning with a pure calculator
slice (proposed M3.52).
