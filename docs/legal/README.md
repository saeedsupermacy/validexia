# Legal Documents — Drafts and Publication Checklist

Everything in this directory is a **draft, not legal advice, and not for
publication** until the checklist below is complete.

- `privacy-policy-draft.md` — privacy policy draft with placeholders.
- `terms-of-service-draft.md` — terms of service draft with placeholders.
- Related: `docs/onboarding/beta-onboarding.md`,
  `docs/operations/data-handling-and-subprocessors.md`.

## Publication checklist

Founder decisions (no defaults invented):

- [ ] Legal entity name, registered address, jurisdiction of formation.
- [ ] Privacy, support, and security contact emails.
- [ ] Governing law and dispute-resolution forum.
- [ ] Pricing/billing/refund terms (or explicit free-beta terms).
- [ ] Retention periods per data category and backup retention.
- [ ] Support channel/hours and any SLA (or explicit none for beta).
- [ ] Minimum-age and acceptable-use enforcement process.

Engineering truth checks (must be true before the matching claim publishes):

- [ ] Live Clerk sign-in verified on staging (identity claims).
- [ ] Durable storage (R2 or chosen provider) activated and smoke-tested;
      subprocessor table updated in the same change.
- [ ] Production/staging hosting deployed; regions recorded; backup and
      restore drill completed.
- [ ] Tenant deletion (M3.56) and owner export (M3.54) are built;
      account-erasure behaviour still to build or explicitly withheld.
- [ ] Analytics/cookie inventory verified for the real frontend.
- [ ] AI provider, if any, approved and live evaluation passed before any
      AI capability claim; otherwise keep fail-closed wording.
- [ ] Scoring, live monitoring, and certification claims remain absent
      until each actually exists and is verified.

Legal review:

- [ ] Qualified counsel reviews privacy policy and terms for the
      jurisdictions served (data-protection rights, transfers, liability,
      indemnities, consumer/business terms).
- [ ] Data-processing agreement template prepared if enterprise beta
      customers require one. `[PLACEHOLDER: DPA not drafted yet.]`
- [ ] Publication mechanics: versioning, effective date, change notice,
      acceptance record at signup.

## Claim discipline

These drafts deliberately state limitations (no scores, no live monitoring,
unverified AI, recorded-not-authenticated evidence, demo data, no
certification). Do not soften those statements for marketing. When a
capability becomes real and verified, update the drafts, the onboarding doc,
and the subprocessor table together.
