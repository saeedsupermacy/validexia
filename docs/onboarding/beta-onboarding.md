# Validexia Beta Onboarding

> Status: beta preparation document. Live sign-in, hosting, and durable
> storage are prepared in code but not yet verified live; steps that depend
> on them are marked. Do not onboard real customer data until the launch
> checklist in `docs/legal/README.md` is satisfied.

## What Validexia does today

Validexia is an AI third-party risk management (TPRM) platform. The backend
supports tenant workspaces, vendor records, evidence documents with
issuer/validity provenance, assessments and findings, control assurance with
independent verification, remediation, monitoring schedules and events, risk
acceptance with expiry, fourth parties and dependencies, scenario records,
reporting exports, and an append-only audit log.

What it does **not** do today:

- No vendor risk scores or grades are emitted by the backend.
- No live external vendor monitoring.
- AI-assisted features fail closed without an approved provider and live AI
  evaluation has not passed; treat any AI output as unverified.
- Evidence provenance records who issued a document and its validity window;
  it does not authenticate the document.
- Interfaces labelled Demo/Simulated show fictional data and pre-scripted
  responses. Never mix demo conclusions with real records.

## Step 1 — Create your workspace (bootstrap)

1. Sign in with the configured identity provider. *(Requires the live Clerk
   deployment; sign-in wiring is environment-gated and the public demo runs
   without it.)*
2. Create your workspace explicitly. You become its owner. One bootstrap
   workspace per user; creating a workspace is never automatic.
3. If you belong to more than one workspace, select the active workspace
   before entering data. Every record belongs to exactly one tenant.

## Step 2 — Invite a second member (required for verification)

Independent checks are built in: a control assessment must be verified by a
different active member than its assessor, and several decisions forbid
self-approval. A solo owner cannot complete those workflows alone.

1. The owner invites the person's identity (invitations are identity-bound,
   expire after seven days, and grant ordinary member access only; no email
   is sent by the product yet, so tell the invitee yourself).
2. The invitee signs in with that exact identity and accepts.
3. The owner can later change roles, suspend, reactivate, or remove members.
   Safeguards prevent removing/demoting/suspending the last active owner and
   block self-lockout.

## Step 3 — Add vendors and risk inputs

1. Create vendor records with service, tier, and arrangement details. Tier
   alone never produces a score.
2. Record risk inputs per vendor — data accessed, business impact,
   substitutability — using the fixed scales, with rationale. Unknown is an
   explicit state; missing inputs are shown as incomplete, never silently
   defaulted.
3. Link evidence citations to inputs where a document supports them.

## Step 4 — Add evidence with provenance

1. Upload evidence documents (PDF, text, Markdown, CSV; 20 MiB and
   2,000-page ceilings). Storage must be configured for the deployment;
   local development storage is non-durable and must not hold real evidence.
2. Record issuer, issuer type, issued/validity dates, scope and limitations.
   Expired or not-yet-valid evidence is surfaced by its derived validity
   status.
3. A different owner/admin may mark provenance reviewed. Review does not
   claim the document is authentic or sufficient.

## Step 5 — Assess and verify controls

1. Record control assurance per vendor across the eight domains, keeping
   implementation and effectiveness separate, with validity up to 12 months.
2. A second active member verifies. Self-verification is rejected by the
   database. Expired assurance is derived and visible, not silently current.

## Step 6 — Remediation, monitoring, and risk acceptance

1. Approved findings can open remediation plans with actions and independent
   human decisions.
2. Create monitoring schedules per target with a cadence. Pause requires a
   reason; resume recomputes the next due date from the resume date and
   keeps an immutable pause history. Monitoring is schedule/record based —
   it is not live external surveillance.
3. Accepting a risk is a formal record: rationale, compensating controls,
   expiry (maximum 12 months), independent approval. Expired acceptances
   demand a fresh decision; renewal supersedes, never edits history.
   Acceptance never closes the underlying finding.

## Step 7 — Reports and audit

- Reporting views show definitions with numerators, denominators, and
  coverage; CSV exports are audited and formula-guarded. Reports are not a
  complete data-portability export.
- The audit log is append-only and hash-chained, visible to owners/admins,
  with tenant-scoped chain verification.

## Beta limitations to plan around

- No email delivery (invitations, expiry notices) yet.
- No self-service tenant deletion, complete export, or account erasure yet.
- No scores, no live monitoring, no verified AI output, no compliance
  certification.
- Frontend invitation/member screens and several backend capabilities may
  not yet have finished UI; the founder's UI direction decision is pending.
- Support, pricing, and SLA: `[PLACEHOLDER: founder to define before beta.]`
