# Validexia Privacy Policy — DRAFT

> **DRAFT — NOT LEGAL ADVICE. NOT FOR PUBLICATION.** This draft describes the
> product as implemented at the time of writing and must be reviewed by the
> founder and qualified legal counsel, with every `[PLACEHOLDER]` completed,
> before it is published or shown to customers as a binding policy.

Last updated: `[PLACEHOLDER: publication date]`
Operator: `[PLACEHOLDER: legal entity name and registered address]`
Privacy contact: `[PLACEHOLDER: privacy contact email]`

## 1. What Validexia is

Validexia is an AI third-party risk management (TPRM) platform under active
development. It helps teams record vendors, evidence, assessments, control
assurance, remediation, monitoring schedules, and risk decisions.

Honest status at the time of this draft:

- The public web interface runs on labelled demonstration data unless a
  deployment is explicitly configured otherwise. Demo data is fictional and
  must not be treated as a record of any real vendor.
- The backend is not yet operated as a generally available hosted service.
  Live identity, durable object storage, and production hosting are prepared
  in code but not verified live. `[PLACEHOLDER: update this section at beta
  launch with the actual hosting arrangement.]`
- The backend does not currently emit vendor risk scores.
- No live external monitoring of vendors is performed.
- AI-assisted features fail closed when no approved model provider is
  configured, and live AI evaluation has not passed. No AI output should be
  relied on as a verified finding.

## 2. Data the product is designed to hold

When a workspace (tenant) is used with real data, the following categories may
be stored:

- **Account and membership data** — identity-provider subject identifier,
  display name/email if supplied by the identity provider, tenant membership,
  role (owner/admin/member), and membership status.
- **Vendor records** — vendor names, services, tiers, arrangements, fourth
  parties, dependency relationships, and risk-input assessments recorded by
  workspace members with rationale and provenance.
- **Evidence** — uploaded documents (PDF, plain text, Markdown, CSV; size and
  page ceilings apply), document metadata, SHA-256 checksums, evidence
  citations, and issuer/validity provenance recorded by members. Recording
  provenance does not authenticate a document.
- **Workflow records** — assessments and findings, remediation plans, human
  decisions, monitoring schedules and events, risk acceptances with expiry,
  control-assurance assessments and verifications, and scenario records.
- **Audit records** — an append-only, hash-chained audit log of significant
  actions (actor, action, target, timestamp, and limited metadata).
- **Technical data** — health/readiness status and error information needed to
  operate the service. `[PLACEHOLDER: confirm logging, analytics, and cookie
  practices for the actual deployment; none are claimed here.]`

Customers should not upload personal data that is not needed for vendor risk
management, and must not upload secrets, credentials, or payment-card data.

## 3. How data is used

Data is used to provide the workspace features described above: tenant-scoped
storage and retrieval, workflow state, audit history, reporting exports
requested by workspace members, and security enforcement (authentication,
authorization, tenant isolation).

Validexia does not sell customer data. `[PLACEHOLDER: confirm advertising,
analytics, and model-training positions with counsel. The current design does
not train models on customer data and sends nothing to an AI provider unless
one is explicitly configured for a deployment.]`

## 4. Tenant isolation and security measures (as implemented)

- Multi-tenant isolation is enforced in PostgreSQL with row-level security;
  the application role has no direct table access and acts through guarded
  database functions that fail closed without a matching tenant context.
- Authentication is designed around Clerk-issued tokens verified by the
  backend. Live Clerk operation is not yet verified; see Section 1.
- Sensitive transitions (approvals, verifications, decisions) require a
  different person from the proposer/assessor where the workflow defines one.
- Audit events are append-only and hash-chained; chain verification is
  tenant-scoped.
- Document storage supports a local development adapter (explicitly
  non-durable, disabled unless opted in) and an S3-compatible adapter
  (disabled by default, not yet verified against a live provider). Downloads
  are server-mediated; no public document URLs are issued by design.

These are engineering measures, not a certification. Validexia makes no claim
of SOC 2, ISO 27001, or other compliance certification at this time.
`[PLACEHOLDER: update only when a certification actually exists.]`

## 5. Subprocessors and sharing

See `docs/operations/data-handling-and-subprocessors.md` for the actual vs
planned subprocessor table. No subprocessor should be listed as active until
it is actually configured for a deployment.

Data may be disclosed if required by law. `[PLACEHOLDER: law-enforcement
request process and customer-notification commitment, subject to counsel.]`

## 6. Retention and deletion

`[PLACEHOLDER: retention periods per data category, backup retention, and
deletion timelines — founder/legal decision required.]`

Built since draft time (M3.54/M3.56): an owner-only structured JSON tenant
data export (document file bytes excluded), and self-service tenant deletion
with a 30-day grace period after which tenant rows, audit history, and stored
documents are hard-deleted, leaving only a minimal non-personal tombstone
(tenant id, purge time, record counts). Remaining honest gaps: no individual
account-erasure workflow (directory/Clerk identities are not deleted by tenant
deletion), and backup retention/erasure reconciliation is still required
before real customer data is accepted.

## 7. Your rights

`[PLACEHOLDER: rights section appropriate to the jurisdictions served
(access, correction, deletion, portability, objection), how to exercise them,
identity verification, and response timelines — counsel required.]`

## 8. International transfers

`[PLACEHOLDER: hosting regions and transfer mechanism once hosting is
chosen. No region is claimed in this draft.]`

## 9. Children

Validexia is a business tool and is not directed at children.
`[PLACEHOLDER: minimum age wording per counsel.]`

## 10. Changes

`[PLACEHOLDER: how material changes are notified and when they take effect.]`

## 11. Contact

`[PLACEHOLDER: privacy contact email and postal address.]`
