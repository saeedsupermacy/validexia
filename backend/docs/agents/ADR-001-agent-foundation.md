# ADR-001: AI agent foundation — custom orchestration on Spring + PostgreSQL

Status: Accepted and implemented (first vertical slice). Date: 2026-11-11.

## Context

Validexia's core vision is an AI-native autonomous TPRM platform: multiple specialised agents,
a central orchestration layer, three autonomy modes (Assist / Approval / Autonomous), human
approval for sensitive actions, resumable execution, complete audit, and strict tenant
isolation. The existing backend provides identity, tenancy (PostgreSQL RLS + SECURITY
DEFINER functions, app role with zero direct grants) and a DB-enforced hash-chain audit trail.

## Decision

Build the orchestration ourselves on Spring + PostgreSQL, in a new top-level module
`com.validexia.agents`, with run/task state persisted in PostgreSQL under the same security
regime as the identity foundation (migration V5). No agent framework is introduced.

- **Spring AI** is a model-integration layer, not an orchestrator (no persistent run state, no
  approval workflow). It may be adopted later purely as the model-provider adapter behind an
  internal planner interface; its user-controlled tool-execution mode
  (`internalToolExecutionEnabled=false`) keeps our gate in charge of every tool call. Note its
  2.0 line is the Spring Boot 4 line; the 1.x line targets Boot 3 only.
- **LangGraph / langgraph4j** would store execution state outside our RLS + definer-function +
  audit regime (its own checkpoint tables; the Java port defaults to object-stream state) — a
  second, unaudited source of truth for the most sensitive state in the product.
- **Temporal** is the strongest durable-execution alternative and the documented escape hatch
  if runs ever wait >24h, execute across services, or outgrow in-process polling. Today it
  would add a separate cluster to operate and duplicate the audit story.
- **Camunda 8** is excluded on licence (self-managed production requires a paid licence).

Full comparison and evidence: RESEARCH-NOTE.md in the milestone's document set
(validexia-agent-foundation). The deciding argument is the security shape, not features: every
framework option keeps execution state in its own store, outside the controls this product's
audit and isolation guarantees rest on.

## The slice

- Migration **V5** (not V4 — V4 is reserved by the paper M1 Logto plan; on a fresh database
  Flyway applies versions in order, so M1's V4 slots in before V5 when authored):
  `agent_definitions`, `agent_runs`, `agent_tasks`, `agent_approvals`, owned by
  `validexia_agents_owner`, RLS enabled, zero direct grants for `validexia_app`, all access via
  SECURITY DEFINER functions with an explicit tenant guard and compare-and-swap transitions.
- `ModeGate` is the single decision point for autonomy: READ executes in all modes;
  ROUTINE_WRITE executes automatically only in AUTONOMOUS; SENSITIVE_WRITE always waits for a
  human decision, in every mode, with no configuration that changes it.
- Tools and agent planners are registered in code (Spring beans). A database definition row
  alone can never make an agent run, and no function or endpoint lets an agent change a
  definition, a tool, or a risk class.
- The engine (`AgentEngine`) executes tasks in order, parks approval-required tasks
  (task → WAITING_APPROVAL, run → WAITING_APPROVAL), resumes after decisions, requeues tasks
  left RUNNING by a dead executor, and never repeats SUCCEEDED tasks. Run creation is
  idempotent per (tenant, idempotency key).
- Audit: run created / task executed / approval requested / approval decided / run succeeded /
  run failed are appended to the existing per-tenant hash chain.
- A deterministic foundation agent (`foundation.echo`) and three mock tools (one per risk
  class) exercise the whole machinery without any model provider or external service.

## Boundaries respected

No authentication or M1-related files touched; no frontend changes; no new dependencies; no
deployment; tenant isolation, RLS and audit controls unchanged for existing modules; all 17
frontend workspaces and the full product vision preserved.

## Known limitations (deliberate, for this slice)

- Audit events record the run's initiating user as actor; a distinct "AI operator" actor type
  in the chain is future work.
- Definition registration via the API is available to any authenticated tenant member;
  restricting it to owner/admin roles is future work.
- The engine executes synchronously inside the creating/deciding request; a background worker
  with polling is the next increment if long-running plans arrive.
- `decideApproval` locates the approval through the tenant's approval list (foundation scale);
  a dedicated by-id definer function can replace it without changing the API.

## Addendum — M3.26 Agent Governance and Authorization Hardening (2026-12-24)

Two known limitations above are now closed; the historical text is preserved.

- **Definition registration is owner/admin only.** `POST /api/v1/agents/definitions` (register
  and update — the upsert is one governed action; no update/delete endpoints exist or were
  added) requires the verified membership role `owner` or `admin` (the existing role model:
  `owner`/`admin`/`member`, enforced via `ReviewerRole`, fail-closed on an absent role). An
  ordinary member may list and inspect definitions but cannot register or administer them; a
  non-member is denied at the authentication filter (`TENANT_ACCESS_DENIED`). No request-body
  field can supply or override the actor, role, or tenant — all three come from the verified
  request context. Planners and tools remain code-registered Spring beans: registration cannot
  create an unknown planner, arbitrary code, an unapproved tool, a risk-class change, or a
  ModeGate bypass, and a database definition row alone still cannot make an agent run.
  Registration writes an `AGENT_DEFINITION_REGISTERED` audit event (verified actor and role)
  in the same transaction; a denied registration writes neither definition nor audit event.
- **Approval decisions resolve by id.** Migration **V32** adds `get_agent_approval(tenant,
  approval)` — SECURITY DEFINER, owner `validexia_agents_owner`, pinned `search_path`,
  fail-closed tenant guard, PUBLIC revoked, execute only for `validexia_app`, no direct table
  grants, no new owner role. It validates the approval→run and approval→task relationships
  in-tenant; a foreign, missing, or relationship-broken approval returns zero rows
  (indistinguishable safe not-found). `decideApproval` semantics are unchanged (no
  self-approval; owner/admin required for SENSITIVE_WRITE; pending-only compare-and-swap,
  decide exactly once, no flip, rejected never resumes as approved), and the decision plus
  its `AGENT_APPROVAL_DECIDED` audit event now commit atomically — a concurrent loser writes
  neither a second decision nor a success audit event. Agent approval remains distinct from
  business decisions (M3.13/M3.14/M3.18/M3.21 surfaces are untouched).
- **ModeGate is unchanged, exactly:** READ executes in every mode; ROUTINE_WRITE waits in
  ASSIST/APPROVAL and executes automatically only in AUTONOMOUS; SENSITIVE_WRITE always waits
  for a human. No database risk class, request downgrade, direct tool invocation, or new mode
  was introduced.
- Tests: `AgentGovernanceTest` (member denied + nothing written, body override ignored,
  owner/admin allowed with atomic audit, non-member denied, by-id foreign/missing
  indistinguishable, 8-thread concurrent decision exactly-once with one audit callback, no
  flip), `AgentsTenantGuardTest` probes `get_agent_approval` for missing/empty/mismatched
  context, `ModeGateTest` matrix unchanged. M3.25 catalog pins hold without change: the new
  function is tenant-guarded (not context-free) and owned by the existing agents owner
  (15 owners preserved).
- Limitations: role enforcement for registration is at the service layer from the verified
  membership role (the database function itself remains tenant-guarded only, consistent with
  every other module's manager gates); definition update shares the registration upsert, so
  there is no separate field-level change history beyond the audit events.
