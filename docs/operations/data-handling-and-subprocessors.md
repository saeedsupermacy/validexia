# Data Handling and Subprocessors — Actual vs Planned

> Operational truth table for beta preparation. "Actual" means configured and
> verified for a deployment. Code that exists but is disabled or unverified
> is **planned**, and must not be represented to customers as active.
> Update this file in the same change that activates any row.

## Subprocessors / external services

| Service | Purpose | Status | Customer data sent |
| --- | --- | --- | --- |
| Clerk | Authentication (token issuance; backend verifies tokens) | **Planned** — sign-in wiring is environment-gated, demo runs without a key, live Clerk unverified | Identity data only, once live |
| Cloudflare R2 (S3-compatible) | Durable evidence document storage | **Planned** — adapter implemented, disabled by default, no account/bucket/key created, live behaviour unverified | Evidence documents, once enabled |
| Local filesystem storage | Development document storage | **Actual in dev only** — explicit opt-in, non-durable, never for real customer evidence | Documents on the dev machine only |
| Hosting provider (backend + PostgreSQL) | Run API and database | **Planned** — Docker image and CI build exist; no production hosting deployed or verified | All workspace data, once deployed |
| Vercel | Frontend demo hosting (auto-deploys on merge to main) | **Actual for demo** — labelled demo data, no backend customer data | Demo data only |
| AI model provider | AI-assisted features | **Not configured** — gateway fails closed without an approved provider; live evaluation unpassed | Nothing until explicitly configured and evaluated |
| Email provider | Invitations/notifications | **None** — no email is sent by the product | Nothing |
| Analytics / tracking | Product analytics | **None claimed** — `[PLACEHOLDER: verify frontend before beta; add row if any]` | — |

## Data categories and where they live

- **Tenant workspace data** (vendors, assessments, findings, remediation,
  monitoring, decisions, risk acceptances, control assurance, scenarios,
  reports): PostgreSQL, tenant-scoped with row-level security; application
  role has no direct table access.
- **Evidence documents**: configured storage adapter only (see table);
  metadata and SHA-256 checksums in PostgreSQL; downloads server-mediated,
  no public/signed URLs by design.
- **Identity data**: identity provider (once live) plus a minimal directory
  record (subject, membership, role, status) in PostgreSQL.
- **Audit log**: append-only, hash-chained, tenant-scoped verification.
- **Secrets**: environment/secret store of the deployment only; never in
  code, docs, or logs. Production configuration validation fails closed on
  missing/malformed required values without printing them.

## Handling rules

1. Zero-spend boundary: no account, bucket, key, hosting, or paid service is
   created without explicit founder approval of the exact cost.
2. No customer data to any AI provider unless that provider is approved for
   the deployment and live evaluation has passed.
3. Demo data must stay labelled and must never be mixed with real records.
4. Evidence provenance is recorded, never presented as authentication.
5. Exports requested by members are audited; CSV exports are
   formula-guarded.

## Known gaps (honest)

- **Deletion**: self-service tenant deletion exists (M3.56: owner-only,
  exact-name confirmation, 30-day grace with owner export/cancel, then
  storage-object deletion via the adapter and hard delete of tenant rows
  including audit history, minimal non-personal tombstone). Still missing:
  individual account erasure (Clerk/directory identities survive), backup
  erasure reconciliation before real data.
- **Export/portability**: report CSVs exist, and an owner-only structured
  JSON tenant data export exists (M3.54: manifest, counts, checksum,
  audited; document file bytes excluded — metadata and evidence quotes
  only). No import/restore path.
- **Backups/restore**: no production backup or restore drill has been run;
  managed-Postgres bootstrap is unverified.
- **Retention periods**: `[PLACEHOLDER: founder/legal decision per
  category.]`
- **Incident response**: `[PLACEHOLDER: owner, severity definitions,
  customer notification timeline.]`
- **Data residency**: `[PLACEHOLDER: regions once hosting/storage chosen.]`
- **Access reviews**: `[PLACEHOLDER: who can access production, review
  cadence — no production exists yet.]`
