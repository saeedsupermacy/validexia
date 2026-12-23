package com.validexia.reporting.application;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The reporting source matrix in code: for each of the eight reports, its source function, the
 * filters it supports, the vocabularies those filters accept, and the definition + coverage of
 * every summary metric and breakdown it can emit. A metric or section the database returns without
 * a definition here fails the report rather than rendering undefined numbers. Metrics Validexia
 * cannot support from stored records are declared UNAVAILABLE, never approximated.
 *
 * <p>Coverage: COMPLETE = every stored record matching the filters is counted; PARTIAL = the stored
 * source is known to be incomplete for the question (e.g. a coverage ratio whose population is only
 * the vendors entered so far, or legacy name-only records); UNAVAILABLE = not derivable from stored
 * records at all.
 */
public final class ReportDefinitions {

  private ReportDefinitions() {}

  public record MetricDef(String id, String label, String definition, String coverage) {}

  public record BreakdownDef(String id, String title, String definition, String coverage) {}

  public record ReportDef(
      String slug,
      String functionName,
      String title,
      String description,
      Set<String> supportedFilters,
      Set<String> statusVocabulary,
      Set<String> severityVocabulary,
      Set<String> targetTypeVocabulary,
      Set<String> eventSourceVocabulary,
      List<MetricDef> summary,
      List<BreakdownDef> breakdowns,
      List<MetricDef> unavailable,
      List<String> limitations,
      boolean monitoringNotice) {}

  private static MetricDef m(String id, String label, String definition) {
    return new MetricDef(id, label, definition, "COMPLETE");
  }

  private static MetricDef mp(String id, String label, String definition) {
    return new MetricDef(id, label, definition, "PARTIAL");
  }

  private static MetricDef mu(String id, String label, String definition) {
    return new MetricDef(id, label, definition, "UNAVAILABLE");
  }

  private static BreakdownDef b(String id, String title, String definition) {
    return new BreakdownDef(id, title, definition, "COMPLETE");
  }

  private static BreakdownDef bp(String id, String title, String definition) {
    return new BreakdownDef(id, title, definition, "PARTIAL");
  }

  private static final String DATE_CREATED =
      " The date range, when applied, keeps records created in [from, to) UTC; status is the"
          + " record's current stored status.";

  public static final List<ReportDef> ALL =
      List.of(
          overview(),
          assessments(),
          arrangements(),
          fourthParties(),
          internalSystems(),
          remediation(),
          monitoringRiskEvents(),
          evidence());

  public static @Nullable ReportDef bySlug(String slug) {
    for (ReportDef def : ALL) {
      if (def.slug().equals(slug)) {
        return def;
      }
    }
    return null;
  }

  public static Map<String, ReportDef> bySlugMap() {
    java.util.LinkedHashMap<String, ReportDef> map = new java.util.LinkedHashMap<>();
    for (ReportDef def : ALL) {
      map.put(def.slug(), def);
    }
    return Map.copyOf(map);
  }

  private static ReportDef overview() {
    return new ReportDef(
        "overview",
        "report_overview",
        "Executive overview",
        "Counts of records currently stored in Validexia across vendors, arrangements, fourth"
            + " parties, systems, access grants, assessments, remediation, monitoring and risk"
            + " events. Entities are not relationships, unverified is not confirmed, and there is"
            + " no overall score.",
        Set.of("from", "to"),
        Set.of(),
        Set.of(),
        Set.of(),
        Set.of(),
        List.of(
            m("vendors_total", "Vendors", "Vendor records stored for this tenant." + DATE_CREATED),
            m(
                "arrangements_total",
                "Arrangements",
                "Third-party arrangement records stored for this tenant." + DATE_CREATED),
            m(
                "arrangements_material",
                "Material arrangements",
                "Arrangements whose recorded materiality determination is Material, out of all"
                    + " arrangements in scope. Materiality is the firm's recorded determination,"
                    + " never computed."
                    + DATE_CREATED),
            m(
                "fourth_party_entities_total",
                "Fourth-party entities",
                "Fourth-party entity records. Entities are distinct from vendor relationships to"
                    + " them."
                    + DATE_CREATED),
            m(
                "fourth_party_relationships_confirmed",
                "Confirmed vendor–fourth-party relationships",
                "Vendor–fourth-party relationship records with status CONFIRMED. Unverified"
                    + " relationships are counted separately and never merged into this number."
                    + DATE_CREATED),
            m(
                "fourth_party_relationships_unverified",
                "Unverified vendor–fourth-party relationships",
                "Relationship records still UNVERIFIED; they are claims awaiting confirmation, not"
                    + " established exposure."
                    + DATE_CREATED),
            m(
                "internal_systems_total",
                "Internal systems",
                "Internal system records stored for this tenant." + DATE_CREATED),
            m(
                "access_grants_active",
                "Active access grants",
                "Access grant records with lifecycle status Active." + DATE_CREATED),
            m(
                "access_grants_active_unverified",
                "Active grants not yet verified",
                "Active access grants whose verification status is Unverified, out of all active"
                    + " grants in scope."
                    + DATE_CREATED),
            m(
                "access_grants_revoked",
                "Revoked access grants",
                "Access grant records with lifecycle status Revoked." + DATE_CREATED),
            m(
                "assessments_open",
                "Open assessments",
                "Assessments in Draft or In Review. No assessment does not mean a vendor passed."
                    + DATE_CREATED),
            m(
                "findings_awaiting_review",
                "Findings awaiting review",
                "Assessment findings in Pending Approval." + DATE_CREATED),
            m(
                "remediation_plans_active",
                "Active remediation plans",
                "Remediation plans in OPEN, IN_PROGRESS, REOPENED or SUBMITTED_FOR_REVIEW."
                    + DATE_CREATED),
            m(
                "remediation_actions_active",
                "Active remediation actions",
                "Remediation actions in NOT_STARTED, IN_PROGRESS or BLOCKED." + DATE_CREATED),
            m(
                "remediation_actions_overdue",
                "Overdue remediation actions",
                "Actions with a due date before today (UTC) that are not COMPLETED. Actions"
                    + " without a due date are not scheduled and never overdue. An overdue action"
                    + " is not by itself a verified risk event."
                    + DATE_CREATED),
            m(
                "monitoring_records_active",
                "Active monitoring records",
                "Monitoring records with status ACTIVE. No monitoring record does not mean a"
                    + " target is safe."
                    + DATE_CREATED),
            m(
                "monitoring_reviews_overdue",
                "Overdue monitoring reviews",
                "ACTIVE monitoring records whose next review date is before today (UTC); paused"
                    + " and closed records are never overdue."
                    + DATE_CREATED),
            m(
                "risk_events_open",
                "Open risk events",
                "Risk events in NEW, TRIAGED or IN_REVIEW, by detected-at time. No event does not"
                    + " mean no risk. The date range applies to detected_at in [from, to) UTC.")),
        List.of(
            b(
                "vendors_by_status",
                "Vendors by status",
                "Vendor records grouped by current stored status, out of all vendors in scope."
                    + DATE_CREATED),
            b(
                "findings_by_status",
                "Findings by status",
                "Assessment findings grouped by current stored status, out of all findings in"
                    + " scope."
                    + DATE_CREATED),
            b(
                "risk_events_open_by_severity",
                "Open risk events by severity",
                "Open risk events grouped by recorded severity; UNASSESSED means severity has not"
                    + " been assessed, not that it is low. Date range applies to detected_at."),
            b(
                "risk_events_open_by_status",
                "Open risk events by status",
                "Open risk events grouped by current stored status. Date range applies to"
                    + " detected_at.")),
        List.of(
            mu(
                "overall_risk_score",
                "Overall risk score",
                "UNAVAILABLE: Validexia does not compute an overall portfolio risk score from"
                    + " these records, so none is shown or approximated.")),
        List.of(
            "Counts describe records entered in Validexia; a vendor, relationship or event that was"
                + " never entered cannot appear.",
            "Trend/history is not reported: no reliable persisted snapshot history exists for these"
                + " counts."),
        false);
  }

  private static ReportDef assessments() {
    return new ReportDef(
        "assessments",
        "report_assessments",
        "Assessments and findings",
        "Assessment and finding records with an explicit vendor-population denominator. Coverage"
            + " here is descriptive only; it is not a compliance rate.",
        Set.of("from", "to", "vendorId", "status", "severity"),
        Set.of("Draft", "In Review", "Approved", "Rejected"),
        Set.of("Critical", "High", "Medium", "Low"),
        Set.of(),
        Set.of(),
        List.of(
            m(
                "assessments_total",
                "Assessments",
                "Assessment records in scope. The date range applies to assessment created_at in"
                    + " [from, to) UTC; status filters the assessment's current status."),
            mp(
                "vendors_with_assessment",
                "Vendors with at least one assessment",
                "Distinct vendors with at least one assessment in scope, out of the vendor"
                    + " population stored for this tenant (the selected vendor only, when a vendor"
                    + " filter is applied). The denominator is vendors entered in Validexia, so"
                    + " this is PARTIAL coverage and not a compliance rate. No assessment does"
                    + " not mean a vendor passed or failed."),
            m(
                "findings_total",
                "Findings",
                "Findings belonging to assessments in scope; the severity filter, when applied,"
                    + " keeps only findings of that recorded severity."),
            m(
                "findings_awaiting_review",
                "Findings awaiting review",
                "Findings in Pending Approval within assessments in scope."),
            m("findings_approved", "Approved findings", "Findings with status Approved in scope."),
            m("findings_rejected", "Rejected findings", "Findings with status Rejected in scope."),
            m(
                "approved_findings_with_remediation",
                "Approved findings with a remediation plan",
                "Approved findings that have at least one remediation plan, out of all approved"
                    + " findings in scope."),
            m(
                "approved_findings_without_remediation",
                "Approved findings without a remediation plan",
                "Approved findings with no remediation plan, out of all approved findings in"
                    + " scope.")),
        List.of(
            b(
                "assessments_by_status",
                "Assessments by status",
                "Assessments in scope grouped by current stored status."),
            b("findings_by_status", "Findings by status", "Findings in scope grouped by status."),
            b(
                "findings_by_severity",
                "Findings by severity",
                "Findings in scope grouped by recorded severity (Critical, High, Medium, Low)."
                    + " Severity is a stored field; findings have no unassessed state."),
            b(
                "findings_by_type",
                "Findings by type",
                "Findings in scope grouped by finding type (Supported, Unsupported, Contradictory,"
                    + " Missing).")),
        List.of(
            mu(
                "assessment_compliance_rate",
                "Assessment compliance rate",
                "UNAVAILABLE: stored assessments do not establish compliance, so no compliance"
                    + " rate is computed or approximated.")),
        List.of(
            "The vendor denominator is the vendors entered in Validexia; vendors never entered are"
                + " invisible to this report.",
            "An approved assessment records a human decision on stored claims; it does not"
                + " independently verify external conditions."),
        false);
  }

  private static ReportDef arrangements() {
    return new ReportDef(
        "arrangements",
        "report_arrangements",
        "Arrangements register",
        "Third-party arrangement records by status, recorded materiality and vendor, with"
            + " fourth-party association presence and detectable missing information.",
        Set.of("from", "to", "vendorId", "arrangementId", "status", "ownerUserId"),
        Set.of("Active", "Ended"),
        Set.of(),
        Set.of(),
        Set.of(),
        List.of(
            m("arrangements_total", "Arrangements", "Arrangement records in scope." + DATE_CREATED),
            m(
                "arrangements_with_fourth_party_association",
                "Arrangements with a fourth-party association",
                "Arrangements with at least one arrangement–fourth-party association record of any"
                    + " status, out of arrangements in scope. An association record is a claim;"
                    + " confirmed associations are counted separately."),
            m(
                "arrangements_with_confirmed_association",
                "Arrangements with a confirmed association",
                "Arrangements with at least one CONFIRMED association record, out of arrangements"
                    + " in scope."),
            m(
                "arrangements_missing_business_function",
                "Missing business function",
                "Arrangements in scope with no business function recorded, out of arrangements in"
                    + " scope."),
            m(
                "arrangements_missing_owner",
                "Missing owner",
                "Arrangements in scope with no owner recorded, out of arrangements in scope."),
            m(
                "arrangements_missing_start_date",
                "Missing start date",
                "Arrangements in scope with no start date recorded, out of arrangements in scope."),
            m(
                "arrangements_missing_end_date",
                "Missing end date",
                "Arrangements in scope with no end date recorded, out of arrangements in scope. A"
                    + " missing end date can be legitimate for an open-ended arrangement."),
            m(
                "arrangements_missing_materiality_basis",
                "Missing materiality basis",
                "Arrangements in scope with no materiality basis recorded, out of arrangements in"
                    + " scope.")),
        List.of(
            b(
                "arrangements_by_status",
                "Arrangements by status",
                "Arrangements in scope grouped by current stored status."),
            b(
                "arrangements_by_materiality",
                "Arrangements by recorded materiality",
                "Arrangements in scope grouped by the firm's recorded materiality determination"
                    + " (Material / Not Material). Materiality is required on every arrangement"
                    + " record, so there is no unknown bucket."),
            b(
                "arrangements_by_vendor",
                "Arrangements by vendor",
                "Arrangements in scope grouped by their vendor, out of arrangements in scope.")),
        List.of(
            mu(
                "arrangement_system_links",
                "Arrangements linked to internal systems",
                "UNAVAILABLE: no arrangement-to-internal-system link is stored, so none is"
                    + " inferred from vendor or name matches.")),
        List.of(
            "Missing-information counts cover only fields that are detectably empty on the stored"
                + " record; a filled field is not thereby correct."),
        false);
  }

  private static ReportDef fourthParties() {
    return new ReportDef(
        "fourth-parties",
        "report_fourth_parties",
        "Fourth-party exposure",
        "Fourth-party entities, vendor relationships and arrangement associations as three separate"
            + " claims, with confirmed/unverified/revoked kept apart and concentration shown as"
            + " distinct vendor/arrangement counts, never as a risk ranking.",
        Set.of("from", "to", "vendorId", "fourthPartyId", "arrangementId", "status"),
        Set.of("UNVERIFIED", "CONFIRMED", "REVOKED", "ENDED"),
        Set.of(),
        Set.of(),
        Set.of(),
        List.of(
            m(
                "fourth_party_entities_total",
                "Fourth-party entities",
                "Fourth-party entity records in scope. The status filter applies to the entity's"
                    + " own status in this section."
                    + DATE_CREATED),
            m(
                "relationships_total",
                "Vendor–fourth-party relationships",
                "Relationship records in scope; the status filter applies to the relationship's"
                    + " status. The arrangement filter applies to association sections only."
                    + DATE_CREATED),
            m(
                "relationships_confirmed",
                "Confirmed relationships",
                "Relationship records with status CONFIRMED. Confirmation of a relationship does"
                    + " not confirm the entity or any arrangement association."),
            m(
                "relationships_confirmed_with_confirmed_entity",
                "Confirmed relationships to a confirmed entity",
                "CONFIRMED relationship records whose fourth-party entity is also CONFIRMED."),
            m(
                "relationships_unverified",
                "Unverified relationships",
                "Relationship records still UNVERIFIED; claims awaiting confirmation, not"
                    + " established exposure."),
            m(
                "relationships_revoked_or_ended",
                "Revoked or ended relationships",
                "Relationship records with status REVOKED or ENDED."),
            m(
                "associations_total",
                "Arrangement associations",
                "Arrangement–fourth-party association records in scope; the status filter applies"
                    + " to the association's status."
                    + DATE_CREATED),
            m(
                "associations_confirmed_valid_parent",
                "Confirmed associations with confirmed parents",
                "CONFIRMED association records whose parent relationship and fourth-party entity"
                    + " are also CONFIRMED. Confirming one claim never confirms the others.")),
        List.of(
            b(
                "entities_by_type",
                "Entities by type",
                "Fourth-party entities in scope by party type."),
            b(
                "entities_by_status",
                "Entities by status",
                "Fourth-party entities in scope by their own status."),
            b(
                "relationships_by_type",
                "Relationships by type",
                "Relationship records in scope by relationship type."),
            b(
                "relationships_by_status",
                "Relationships by status",
                "Relationship records in scope by status; unverified is never merged with"
                    + " confirmed."),
            b(
                "associations_by_status",
                "Associations by status",
                "Association records in scope by status."),
            b(
                "concentration_distinct_vendors",
                "Distinct vendors per fourth party (confirmed relationships)",
                "For each fourth party, the number of distinct vendors with a CONFIRMED"
                    + " relationship to it. This is a count of recorded relationships, not a risk"
                    + " score or ranking; no percentage is shown because there is no reliable"
                    + " population denominator."),
            b(
                "concentration_distinct_arrangements",
                "Distinct arrangements per fourth party (confirmed associations)",
                "For each fourth party, the number of distinct arrangements with a CONFIRMED"
                    + " association whose parent relationship is also CONFIRMED. A count of"
                    + " recorded associations, not a risk score or ranking.")),
        List.of(
            mu(
                "fourth_party_risk_ranking",
                "Fourth-party risk ranking",
                "UNAVAILABLE: stored relationship counts do not establish relative risk, so no"
                    + " ranking or score is produced.")),
        List.of(
            "Legacy name-only vendor dependent-system names are never name-matched into fourth"
                + " parties; only explicit relationship records count here.",
            "A vendor-associated internal system is not fourth-party access and is not reported as"
                + " such."),
        false);
  }

  private static ReportDef internalSystems() {
    return new ReportDef(
        "internal-systems",
        "report_internal_systems",
        "Internal systems and access",
        "Internal system records and vendor access grant records by privilege, method, lifecycle"
            + " and verification. A grant record is a stored claim about access, not proof of"
            + " direct access.",
        Set.of("from", "to", "vendorId", "systemId", "status", "ownerUserId"),
        Set.of("Active", "Retired", "Suspended", "Revoked"),
        Set.of(),
        Set.of(),
        Set.of(),
        List.of(
            m(
                "internal_systems_total",
                "Internal systems",
                "Internal system records in scope. The status filter Active/Retired applies to"
                    + " systems; Suspended/Revoked apply to grants only. The owner filter applies"
                    + " to the system owner."
                    + DATE_CREATED),
            m(
                "access_grants_total",
                "Access grants",
                "Access grant records in scope." + DATE_CREATED),
            m(
                "access_grants_active_unverified",
                "Active grants not yet verified",
                "Active grants with verification status Unverified, out of active grants in scope."
                    + " Unverified is not confirmed."),
            m(
                "systems_with_vendor_associated_grant",
                "Systems with a vendor-associated grant",
                "Systems in scope with at least one access grant record naming a vendor, out of"
                    + " systems in scope. Vendor-associated means a grant record exists; it does"
                    + " not by itself prove the vendor can directly access the system. When a vendor filter is applied, only that vendor's grant records count."),
            m(
                "systems_without_grants",
                "Systems without grant records",
                "Systems in scope with no access grant records, out of systems in scope. No grant"
                    + " record does not prove no access exists outside Validexia. When a vendor filter is applied, this means no grant records for that vendor."),
            m(
                "active_grants_to_retired_systems",
                "Active grants to retired systems",
                "Active grant records pointing at a Retired internal system; an inconsistency to"
                    + " review, counted as stored."),
            mp(
                "legacy_vendor_dependent_system_names",
                "Legacy vendor dependent-system names",
                "Name-only dependent-system entries recorded on vendors. These are PARTIAL:"
                    + " free-text names, never matched to internal systems or fourth parties.")),
        List.of(
            b("systems_by_status", "Systems by status", "Internal systems in scope by status."),
            b(
                "grants_by_privilege",
                "Grants by privilege level",
                "Access grants in scope by recorded privilege level (Read, Write, Admin)."),
            b(
                "grants_by_method",
                "Grants by access method",
                "Access grants in scope by recorded access method."),
            b(
                "grants_by_lifecycle",
                "Grants by lifecycle status",
                "Access grants in scope by lifecycle status (Active, Suspended, Revoked)."),
            b(
                "grants_by_verification",
                "Grants by verification status",
                "Access grants in scope by verification status (Unverified, Confirmed, Rejected)."
                    + " Unverified is never merged with confirmed."),
            b(
                "grants_by_source",
                "Grants by source",
                "Access grants in scope by recorded source kind; Unknown stays unknown.")),
        List.of(
            mu(
                "system_category",
                "Systems by category",
                "UNAVAILABLE: internal system records store no category field."),
            mu(
                "system_criticality",
                "Systems by criticality",
                "UNAVAILABLE: internal system records store no criticality field; vendor tier is"
                    + " not reinterpreted as system criticality.")),
        List.of(
            "Grant records describe access as entered in Validexia; they are not independently"
                + " verified against the systems themselves."),
        false);
  }

  private static ReportDef remediation() {
    return new ReportDef(
        "remediation",
        "report_remediation",
        "Remediation and decisions",
        "Remediation plans, actions and human decisions. Submitted is not approved, risk-accepted"
            + " is not resolved, and an overdue action is not a verified risk event.",
        Set.of("from", "to", "vendorId", "status", "severity", "ownerUserId"),
        Set.of(
            "OPEN", "IN_PROGRESS", "SUBMITTED_FOR_REVIEW", "REOPENED", "CLOSED", "RISK_ACCEPTED"),
        Set.of("Critical", "High", "Medium", "Low"),
        Set.of(),
        Set.of(),
        List.of(
            m(
                "plans_total",
                "Remediation plans",
                "Plan records in scope. The date range applies to plan created_at for plan"
                    + " sections, action created_at for action sections, and decided_at for"
                    + " decisions; status filters the plan's current status, severity the linked"
                    + " finding's severity, owner the plan owner."),
            m(
                "plans_active",
                "Active plans",
                "Plans in OPEN, IN_PROGRESS, REOPENED or SUBMITTED_FOR_REVIEW."),
            m(
                "plans_submitted_awaiting_decision",
                "Submitted, awaiting decision",
                "Plans in SUBMITTED_FOR_REVIEW. Submitted is not approved."),
            m(
                "plans_closed",
                "Closed plans",
                "Plans with status CLOSED after a human decision. Closed is reported separately"
                    + " from risk-accepted."),
            m(
                "plans_risk_accepted",
                "Risk-accepted plans",
                "Plans with status RISK_ACCEPTED. Accepted risk is not resolved risk."),
            m(
                "plans_overdue",
                "Overdue plans",
                "Plans with a due date before today (UTC) that are not CLOSED or RISK_ACCEPTED."
                    + " Plans without a due date are not scheduled and never overdue."),
            m("actions_total", "Remediation actions", "Action records in scope."),
            m(
                "actions_overdue",
                "Overdue actions",
                "Actions with a due date before today (UTC) that are not COMPLETED. An overdue"
                    + " action is not by itself a verified risk event."),
            m(
                "actions_unassigned_open",
                "Open actions without an owner",
                "Actions not COMPLETED with no owner recorded."),
            m(
                "approved_findings_with_plan",
                "Approved findings with a remediation plan",
                "Approved findings with at least one plan, out of approved findings in scope. For"
                    + " this pair the date range applies to finding created_at and the plan-status"
                    + " and owner filters do not apply."),
            m(
                "approved_findings_without_plan",
                "Approved findings without a remediation plan",
                "Approved findings with no plan, out of approved findings in scope (same filter"
                    + " scope as the paired metric).")),
        List.of(
            b("plans_by_status", "Plans by status", "Plans in scope by current stored status."),
            b(
                "actions_by_status",
                "Actions by status",
                "Actions in scope by current stored status."),
            b(
                "decisions_by_type",
                "Decisions by type",
                "Human remediation decisions in scope by type (CLOSE_COMPLETED, ACCEPT_RISK,"
                    + " REJECT_SUBMISSION, REOPEN), by decided_at."),
            b(
                "open_actions_by_owner",
                "Open actions by owner",
                "Actions not COMPLETED grouped by action owner; Unassigned is shown explicitly,"
                    + " never dropped."),
            b("plans_by_owner", "Plans by owner", "Plans in scope grouped by plan owner.")),
        List.of(
            mu(
                "verified_resolution_rate",
                "Independently verified resolution rate",
                "UNAVAILABLE: closure records a human decision in Validexia; no independent"
                    + " verification of the underlying condition is stored.")),
        List.of(
            "Owner names are display names recorded for tenant members; members without a display"
                + " name appear as Unnamed member."),
        false);
  }

  private static ReportDef monitoringRiskEvents() {
    return new ReportDef(
        "monitoring-risk-events",
        "report_monitoring_risk_events",
        "Monitoring and risk events",
        "Monitoring records, completed reviews and risk events. Manual (user-reported) events are"
            + " always reported separately from internally generated ones.",
        Set.of(
            "from",
            "to",
            "vendorId",
            "arrangementId",
            "fourthPartyId",
            "systemId",
            "status",
            "severity",
            "ownerUserId",
            "targetType",
            "eventSource"),
        Set.of(
            "ACTIVE",
            "PAUSED",
            "CLOSED",
            "NEW",
            "TRIAGED",
            "IN_REVIEW",
            "RESOLVED",
            "ACCEPTED",
            "FALSE_POSITIVE"),
        Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL", "UNASSESSED"),
        Set.of("VENDOR", "FOURTH_PARTY", "ARRANGEMENT", "INTERNAL_SYSTEM", "ACCESS_GRANT"),
        Set.of("INTERNAL_DOMAIN_EVENT", "MANUAL_OBSERVATION"),
        List.of(
            m(
                "monitoring_records_total",
                "Monitoring records",
                "Monitoring records in scope. The date range applies to record created_at for"
                    + " record sections, reviewed_at for reviews, detected_at for events and"
                    + " decided_at for decisions. A record status (ACTIVE/PAUSED/CLOSED) filters"
                    + " records; an event status filters events."),
            m(
                "monitoring_records_active",
                "Active monitoring records",
                "Records with status ACTIVE."),
            m(
                "monitoring_reviews_overdue",
                "Overdue monitoring reviews",
                "ACTIVE records whose next review date is before today (UTC); paused and closed"
                    + " records are never overdue. No monitoring record does not mean a target is"
                    + " safe."),
            m(
                "reviews_in_range",
                "Reviews completed in range",
                "Monitoring reviews with reviewed_at in [from, to) UTC (all reviews when no range"
                    + " is applied), for records matching the target/owner filters. Status, severity and event-source filters apply to the record/event sections, not to reviews."),
            m("risk_events_total", "Risk events", "Risk event records in scope, by detected_at."),
            m(
                "risk_events_open",
                "Open risk events",
                "Events in NEW, TRIAGED or IN_REVIEW. No event does not mean no risk."),
            m(
                "risk_events_manual",
                "User-reported (manual) events",
                "Events with source MANUAL_OBSERVATION, entered by users and labelled as such."),
            m(
                "risk_events_internal",
                "Internally generated events",
                "Events with source INTERNAL_DOMAIN_EVENT, generated from supported changes within"
                    + " Validexia."),
            m(
                "risk_events_with_finding_link",
                "Events linked to a finding",
                "Events in scope with a stored finding link."),
            m(
                "risk_events_with_remediation_link",
                "Events linked to a remediation plan",
                "Events in scope with a stored remediation plan link."),
            m(
                "risk_events_with_evidence_link",
                "Events with an evidence link",
                "Events in scope with at least one active document evidence link. A link is not"
                    + " proof of the event.")),
        List.of(
            b(
                "records_by_target_type",
                "Monitoring records by target type",
                "Records in scope by target type."),
            b("records_by_status", "Monitoring records by status", "Records in scope by status."),
            b(
                "records_by_cadence",
                "Monitoring records by cadence",
                "Records in scope by cadence."),
            b(
                "reviews_by_outcome",
                "Reviews by outcome",
                "Reviews in range by recorded outcome (NO_CHANGE, ISSUE_IDENTIFIED,"
                    + " FOLLOW_UP_REQUIRED)."),
            b(
                "events_by_source",
                "Events by source",
                "Events in scope by source; manual and internal are never merged."),
            b(
                "events_by_severity",
                "Events by severity",
                "Events in scope by recorded severity; UNASSESSED means not yet assessed, not"
                    + " low."),
            b("events_by_status", "Events by status", "Events in scope by current stored status."),
            b("events_by_type", "Events by type", "Events in scope by event type."),
            b(
                "event_decisions_by_type",
                "Event decisions by type",
                "Human risk-event decisions in scope by type (RESOLVE, ACCEPT_RISK,"
                    + " FALSE_POSITIVE, REOPEN), by decided_at. Accepted is not resolved.")),
        List.of(
            mu(
                "vendor_status_change_events",
                "Vendor-status-change events",
                "UNAVAILABLE: vendor status changes do not generate risk events in Validexia, so"
                    + " their absence here is a coverage limit, not evidence none occurred."),
            mu(
                "remediation_overdue_events",
                "Remediation-overdue events",
                "UNAVAILABLE: overdue remediation does not generate risk events in Validexia; see"
                    + " the remediation report for overdue counts."),
            mu(
                "external_monitoring_coverage",
                "External continuous monitoring coverage",
                "UNAVAILABLE: external continuous monitoring is not enabled.")),
        List.of(
            "Severity UNASSESSED is shown as its own bucket and never treated as low severity.",
            "Reviews and events outside the applied date range are excluded by their own"
                + " timestamps, as defined per metric."),
        true);
  }

  private static ReportDef evidence() {
    return new ReportDef(
        "evidence",
        "report_evidence",
        "Evidence coverage",
        "Stored documents and active evidence links by target, with per-domain link coverage."
            + " Linked is not verified, and no document contents are included.",
        Set.of("from", "to", "vendorId", "status", "targetType"),
        Set.of("Pending", "Processing", "Ready", "Failed"),
        Set.of(),
        Set.of(
            "VENDOR",
            "ARRANGEMENT",
            "ASSESSMENT",
            "FOURTH_PARTY",
            "REMEDIATION_PLAN",
            "RISK_EVENT",
            "MONITORING_RECORD",
            "ACCESS_GRANT",
            "VENDOR_FOURTH_PARTY_RELATIONSHIP",
            "ARRANGEMENT_FOURTH_PARTY_ASSOCIATION"),
        Set.of(),
        List.of(
            m(
                "documents_total",
                "Documents",
                "Document records in scope. The date range applies to document created_at for"
                    + " document sections and to link created_at for link/coverage sections; the"
                    + " vendor filter applies to the document's recorded vendor; status filters"
                    + " processing status."),
            m(
                "documents_linked",
                "Documents with an active evidence link",
                "Documents in scope with at least one active (not unlinked) evidence link in any"
                    + " link table, out of documents in scope. Linked is not verified or proof."),
            m(
                "documents_unlinked",
                "Documents without an evidence link",
                "Documents in scope with no active evidence link, out of documents in scope. No"
                    + " link in Validexia does not mean evidence is absent outside it."),
            mp(
                "vendors_with_evidence_link",
                "Vendors with an evidence link",
                "Distinct vendors with at least one active document evidence link, out of vendors"
                    + " stored for this tenant (the selected vendor only, when a vendor filter"
                    + " is applied). PARTIAL: the population is vendors entered in"
                    + " Validexia."),
            mp(
                "arrangements_with_evidence_link",
                "Arrangements with an evidence link",
                "Distinct arrangements with an active evidence link, out of arrangements stored."
                    + " PARTIAL population, as above."),
            mp(
                "assessments_with_evidence_link",
                "Assessments with an evidence link",
                "Distinct assessments with an active evidence link, out of assessments stored."
                    + " PARTIAL population, as above."),
            mp(
                "fourth_parties_with_evidence_link",
                "Fourth parties with an evidence link",
                "Distinct fourth-party entities with an active evidence link, out of entities"
                    + " stored. PARTIAL population, as above."),
            mp(
                "remediation_plans_with_evidence_link",
                "Remediation plans with an evidence link",
                "Distinct remediation plans with an active evidence link, out of plans stored."
                    + " PARTIAL population, as above."),
            mp(
                "risk_events_with_evidence_link",
                "Risk events with an evidence link",
                "Distinct risk events with an active evidence link, out of events stored. PARTIAL"
                    + " population, as above."),
            mp(
                "monitoring_records_with_evidence_link",
                "Monitoring records with an evidence link",
                "Distinct monitoring records with an active evidence link, out of records stored."
                    + " PARTIAL population, as above.")),
        List.of(
            b(
                "documents_by_type",
                "Documents by file type",
                "Documents in scope by stored file type. Contents are never included."),
            b(
                "documents_by_processing_status",
                "Documents by processing status",
                "Documents in scope by processing status (Pending, Processing, Ready, Failed)."),
            bp(
                "links_by_target_type",
                "Active evidence links by target type",
                "Active links grouped by target type across the document evidence link table and"
                    + " the specialised access-grant / fourth-party evidence tables. PARTIAL: link"
                    + " kinds exist only for the target types listed; no percentage is shown"
                    + " because link kinds have no common population denominator.")),
        List.of(
            mu(
                "evidence_verification",
                "Verified evidence",
                "UNAVAILABLE: an evidence link records that a document was attached; Validexia does"
                    + " not verify document contents or authenticity in this report.")),
        List.of(
            "Coverage denominators are records stored in Validexia; records never entered cannot"
                + " appear in either side of the ratio.",
            "Unlinked links (previously removed) are excluded; only active links count."),
        false);
  }
}
