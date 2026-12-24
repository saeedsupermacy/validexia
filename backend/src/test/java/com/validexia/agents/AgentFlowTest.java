package com.validexia.agents;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.validexia.agents.application.foundation.FoundationEchoAgent;
import com.validexia.agents.application.foundation.ToolInvocationLog;
import com.validexia.agents.infrastructure.AgentsRepository;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * End-to-end agent foundation flows through the real filter chain: a run in APPROVAL mode walks
 * task by task, parking each write for a human decision; AUTONOMOUS executes the routine write but
 * still parks the sensitive one; a rejection fails the run; tenants cannot see each other.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class AgentFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;
  @Autowired AgentsRepository agentsRepository;
  @Autowired ToolInvocationLog invocationLog;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private final ObjectMapper json = new ObjectMapper();

  @BeforeEach
  void clearLog() {
    invocationLog.clear();
  }

  private String token(String subject) throws Exception {
    // 60 seconds: the verifier enforces its own exp-iat ceiling, like SessionFlowTest.
    return TestTokens.mint(
        TestClerkConfig.key(), Instant.now(), 60, Map.of("sub", subject, "sid", "s-" + subject));
  }

  /** Creates a tenant and a provisioned admin member; returns the tenant id. */
  private UUID tenantWithMember(String subject) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Agent Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String token = token(subject);
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk());
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, 'admin')",
        userId,
        tenantId);
    return tenantId;
  }

  private void registerEcho(String token, UUID tenantId) throws Exception {
    mvc.perform(
            post("/api/v1/agents/definitions")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"agentKey\":\"foundation.echo\",\"name\":\"Echo\",\"kind\":\"DETERMINISTIC\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.agentKey").value("foundation.echo"));
  }

  private JsonNode createRun(String token, UUID tenantId, String mode, String idempotencyKey)
      throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/agents/runs")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"agentKey\":\"foundation.echo\",\"objective\":\"review Acme\",\"mode\":\""
                            + mode
                            + "\",\"idempotencyKey\":\""
                            + idempotencyKey
                            + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString());
  }

  private JsonNode createRunWithContext(
      String token, UUID tenantId, String mode, String idempotencyKey, String contextJson)
      throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/agents/runs")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"agentKey\":\"foundation.echo\",\"objective\":\"review Acme\",\"mode\":\""
                            + mode
                            + "\",\"idempotencyKey\":\""
                            + idempotencyKey
                            + "\",\"context\":"
                            + json.writeValueAsString(contextJson)
                            + "}"))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString());
  }

  private JsonNode listRuns(String token, UUID tenantId, String query) throws Exception {
    MvcResult result =
        mvc.perform(
                get("/api/v1/agents/runs" + query)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString());
  }

  private UUID pendingApprovalId(String token, UUID tenantId) throws Exception {
    MvcResult result =
        mvc.perform(
                get("/api/v1/agents/approvals")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode approvals = json.readTree(result.getResponse().getContentAsString());
    assertEquals(1, approvals.size(), "expected exactly one pending approval");
    return UUID.fromString(approvals.get(0).get("id").asText());
  }

  private JsonNode decide(String token, UUID tenantId, UUID approvalId, String decision)
      throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/agents/approvals/" + approvalId + "/decision")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"decision\":\"" + decision + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString());
  }

  /** A decision attempt without a status expectation, for authorization-denial cases. */
  private MvcResult decideRaw(String token, UUID tenantId, UUID approvalId, String decision)
      throws Exception {
    return mvc.perform(
            post("/api/v1/agents/approvals/" + approvalId + "/decision")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"" + decision + "\"}"))
        .andReturn();
  }

  /**
   * Provisions an additional user with the given role in the tenant and returns their token.
   * Decisions in these tests are made by someone other than the run's initiator: the initiator may
   * never decide their own run's approvals.
   */
  private String memberToken(UUID tenantId, String role) throws Exception {
    String subject = "agent-member-" + UUID.randomUUID();
    String token = token(subject);
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk());
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, ?)",
        userId,
        tenantId,
        role);
    return token;
  }

  @Test
  void runsFilterByVendorAndAgentWithoutExposingContext() throws Exception {
    String subject = "agent-discoverability-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);
    registerEcho(token, tenantId);

    UUID vendorA = UUID.randomUUID();
    UUID vendorB = UUID.randomUUID();
    JsonNode runA =
        createRunWithContext(
            token, tenantId, "ASSIST", "disc-a", "{\"vendorId\":\"" + vendorA + "\"}");
    createRunWithContext(token, tenantId, "ASSIST", "disc-b", "{\"vendorId\":\"" + vendorB + "\"}");
    createRun(token, tenantId, "ASSIST", "disc-plain");

    // The context drives filtering internally but is never exposed: neither the create
    // response nor the single-run view carries a context field.
    assertFalse(runA.has("context"), "the create response must not expose the run context");
    MvcResult single =
        mvc.perform(
                get("/api/v1/agents/runs/" + runA.get("id").asText())
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode singleRun = json.readTree(single.getResponse().getContentAsString());
    assertFalse(singleRun.has("context"), "the single-run view must not expose the run context");

    // Unfiltered: all three runs, none exposing a context member.
    JsonNode all = listRuns(token, tenantId, "");
    assertEquals(3, all.size());
    for (JsonNode run : all) {
      assertFalse(run.has("context"), "no run view carries a context field");
    }

    // Vendor filter: exactly the run whose context names that vendor.
    JsonNode forA = listRuns(token, tenantId, "?vendorId=" + vendorA);
    assertEquals(1, forA.size());
    assertEquals(runA.get("id").asText(), forA.get(0).get("id").asText());
    assertEquals(0, listRuns(token, tenantId, "?vendorId=" + UUID.randomUUID()).size());

    // Agent filter, and both filters combined.
    assertEquals(3, listRuns(token, tenantId, "?agentKey=foundation.echo").size());
    assertEquals(0, listRuns(token, tenantId, "?agentKey=vendor.intelligence").size());
    JsonNode combined = listRuns(token, tenantId, "?agentKey=foundation.echo&vendorId=" + vendorB);
    assertEquals(1, combined.size());

    // A malformed vendor filter is a validation error, not a silent empty list.
    mvc.perform(
            get("/api/v1/agents/runs?vendorId=not-a-uuid")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isBadRequest());

    // Tenant isolation: another tenant filtering by this tenant's vendor sees nothing.
    String otherSubject = "agent-discoverability-other-" + UUID.randomUUID();
    UUID otherTenantId = tenantWithMember(otherSubject);
    String otherToken = token(otherSubject);
    assertEquals(0, listRuns(otherToken, otherTenantId, "?vendorId=" + vendorA).size());
    assertEquals(0, listRuns(otherToken, otherTenantId, "").size());
  }

  @Test
  void runContextNeverLeaksIntoAnyRunResponse() throws Exception {
    String subject = "agent-context-secrecy-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);
    registerEcho(token, tenantId);

    // A distinctive sentinel in caller-supplied context, alongside a vendorId so the
    // internal vendor filter must still find this run.
    String sentinel = "SENTINEL-" + UUID.randomUUID();
    UUID vendorId = UUID.randomUUID();
    JsonNode created =
        createRunWithContext(
            token,
            tenantId,
            "ASSIST",
            "sentinel-run",
            "{\"vendorId\":\"" + vendorId + "\",\"note\":\"" + sentinel + "\"}");
    String runId = created.get("id").asText();

    // Create response.
    assertFalse(created.toString().contains(sentinel), "create response leaks the context");
    assertFalse(created.has("context"));

    // List responses — unfiltered and vendor-filtered (the filter still finds the run,
    // proving the context is used internally while never being returned).
    JsonNode all = listRuns(token, tenantId, "");
    assertFalse(all.toString().contains(sentinel), "list response leaks the context");
    JsonNode filtered = listRuns(token, tenantId, "?vendorId=" + vendorId);
    assertEquals(1, filtered.size(), "vendor filtering still uses the internal context");
    assertEquals(runId, filtered.get(0).get("id").asText());
    assertFalse(filtered.toString().contains(sentinel), "filtered list leaks the context");

    // Single-run response, as a raw body.
    MvcResult single =
        mvc.perform(
                get("/api/v1/agents/runs/" + runId)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andReturn();
    String singleBody = single.getResponse().getContentAsString();
    assertFalse(singleBody.contains(sentinel), "single-run response leaks the context");
    assertFalse(json.readTree(singleBody).has("context"));

    // Resume response (the run is parked in WAITING_APPROVAL; resume returns its view).
    MvcResult resumed =
        mvc.perform(
                post("/api/v1/agents/runs/" + runId + "/resume")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andReturn();
    String resumedBody = resumed.getResponse().getContentAsString();
    assertFalse(resumedBody.contains(sentinel), "resume response leaks the context");
    assertFalse(json.readTree(resumedBody).has("context"));

    // Approval-decision response (decided by a second admin — never the run's initiator).
    UUID approvalId = pendingApprovalId(token, tenantId);
    JsonNode decided = decide(memberToken(tenantId, "admin"), tenantId, approvalId, "APPROVED");
    assertFalse(decided.toString().contains(sentinel), "decision response leaks the context");
    assertFalse(decided.has("context"));
  }

  @Test
  void approvalModeParksEachWriteAndCompletesAfterApprovals() throws Exception {
    String subject = "agent-approval-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);
    registerEcho(token, tenantId);

    JsonNode run = createRun(token, tenantId, "APPROVAL", "k-approval");
    String decider = memberToken(tenantId, "admin");
    assertEquals("WAITING_APPROVAL", run.get("state").asText());
    assertEquals("SUCCEEDED", run.get("tasks").get(0).get("state").asText());
    assertEquals("WAITING_APPROVAL", run.get("tasks").get(1).get("state").asText());
    assertEquals(0, invocationLog.count(FoundationEchoAgent.WRITE_TOOL));
    assertEquals(0, invocationLog.count(FoundationEchoAgent.SENSITIVE_TOOL));

    JsonNode afterFirst = decide(decider, tenantId, pendingApprovalId(token, tenantId), "APPROVED");
    assertEquals("WAITING_APPROVAL", afterFirst.get("state").asText());
    assertEquals("SUCCEEDED", afterFirst.get("tasks").get(1).get("state").asText());
    assertEquals("WAITING_APPROVAL", afterFirst.get("tasks").get(2).get("state").asText());
    assertEquals(1, invocationLog.count(FoundationEchoAgent.WRITE_TOOL));
    assertEquals(0, invocationLog.count(FoundationEchoAgent.SENSITIVE_TOOL));

    JsonNode done = decide(decider, tenantId, pendingApprovalId(token, tenantId), "APPROVED");
    assertEquals("SUCCEEDED", done.get("state").asText());
    assertEquals("SUCCEEDED", done.get("tasks").get(2).get("state").asText());
    assertEquals(1, invocationLog.count(FoundationEchoAgent.SENSITIVE_TOOL));
  }

  @Test
  void autonomousModeRunsRoutineWriteButStillParksSensitive() throws Exception {
    String subject = "agent-auto-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);
    registerEcho(token, tenantId);

    JsonNode run = createRun(token, tenantId, "AUTONOMOUS", "k-auto");
    String decider = memberToken(tenantId, "admin");
    assertEquals("WAITING_APPROVAL", run.get("state").asText());
    assertEquals("SUCCEEDED", run.get("tasks").get(1).get("state").asText());
    assertEquals(1, invocationLog.count(FoundationEchoAgent.WRITE_TOOL));
    assertEquals(0, invocationLog.count(FoundationEchoAgent.SENSITIVE_TOOL));

    JsonNode done = decide(decider, tenantId, pendingApprovalId(token, tenantId), "APPROVED");
    assertEquals("SUCCEEDED", done.get("state").asText());
  }

  @Test
  void rejectionFailsTheRunAndTheSensitiveToolNeverRuns() throws Exception {
    String subject = "agent-reject-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);
    registerEcho(token, tenantId);

    JsonNode run = createRun(token, tenantId, "AUTONOMOUS", "k-reject");
    assertEquals("WAITING_APPROVAL", run.get("state").asText());
    JsonNode failed =
        decide(
            memberToken(tenantId, "admin"),
            tenantId,
            pendingApprovalId(token, tenantId),
            "REJECTED");
    assertEquals("FAILED", failed.get("state").asText());
    assertEquals("FAILED", failed.get("tasks").get(2).get("state").asText());
    assertEquals(0, invocationLog.count(FoundationEchoAgent.SENSITIVE_TOOL));
  }

  @Test
  void initiatorCannotDecideTheirOwnRunsApprovals() throws Exception {
    String subject = "agent-self-approval-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);
    registerEcho(token, tenantId);

    JsonNode run = createRun(token, tenantId, "APPROVAL", "k-self");
    assertEquals("WAITING_APPROVAL", run.get("state").asText());
    UUID approvalId = pendingApprovalId(token, tenantId);

    // The initiator is an admin, so the reviewer role is satisfied — but self-approval is not:
    // the user who started a run may never decide its approvals, at any risk class.
    MvcResult refused = decideRaw(token, tenantId, approvalId, "APPROVED");
    assertEquals(403, refused.getResponse().getStatus());
    assertEquals(
        "SELF_APPROVAL_NOT_ALLOWED",
        json.readTree(refused.getResponse().getContentAsString()).get("code").asText());
    // Nothing was decided: the same approval is still pending.
    assertEquals(approvalId, pendingApprovalId(token, tenantId));

    // A reviewer who did not start the run (here, an owner) can decide it.
    JsonNode after = decide(memberToken(tenantId, "owner"), tenantId, approvalId, "APPROVED");
    assertEquals("WAITING_APPROVAL", after.get("state").asText());
  }

  @Test
  void memberDecidesRoutineApprovalsButNotSensitiveOnes() throws Exception {
    String subject = "agent-roles-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);
    registerEcho(token, tenantId);
    String member = memberToken(tenantId, "member");
    String admin = memberToken(tenantId, "admin");

    JsonNode run = createRun(token, tenantId, "APPROVAL", "k-roles");
    assertEquals("WAITING_APPROVAL", run.get("state").asText());

    // The first parked task is the ROUTINE_WRITE: any active member may decide it.
    JsonNode afterRoutine =
        decide(member, tenantId, pendingApprovalId(token, tenantId), "APPROVED");
    assertEquals("WAITING_APPROVAL", afterRoutine.get("state").asText());
    assertEquals(1, invocationLog.count(FoundationEchoAgent.WRITE_TOOL));

    // The second parked task is the SENSITIVE_WRITE: a plain member is not a reviewer.
    UUID sensitiveApproval = pendingApprovalId(token, tenantId);
    MvcResult refused = decideRaw(member, tenantId, sensitiveApproval, "APPROVED");
    assertEquals(403, refused.getResponse().getStatus());
    assertEquals(
        "REVIEWER_ROLE_REQUIRED",
        json.readTree(refused.getResponse().getContentAsString()).get("code").asText());
    assertEquals(0, invocationLog.count(FoundationEchoAgent.SENSITIVE_TOOL));
    assertEquals(sensitiveApproval, pendingApprovalId(token, tenantId));

    // An admin who did not start the run decides it, and the run completes.
    JsonNode done = decide(admin, tenantId, sensitiveApproval, "APPROVED");
    assertEquals("SUCCEEDED", done.get("state").asText());
    assertEquals(1, invocationLog.count(FoundationEchoAgent.SENSITIVE_TOOL));
  }

  @Test
  void assistModeParksTheFirstWrite() throws Exception {
    String subject = "agent-assist-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);
    registerEcho(token, tenantId);

    JsonNode run = createRun(token, tenantId, "ASSIST", "k-assist");
    assertEquals("WAITING_APPROVAL", run.get("state").asText());
    assertEquals("SUCCEEDED", run.get("tasks").get(0).get("state").asText());
    assertEquals("WAITING_APPROVAL", run.get("tasks").get(1).get("state").asText());
  }

  @Test
  void runsAreTenantIsolatedAndCreationIsIdempotent() throws Exception {
    String subjectA = "agent-iso-a-" + UUID.randomUUID();
    String subjectB = "agent-iso-b-" + UUID.randomUUID();
    UUID tenantA = tenantWithMember(subjectA);
    UUID tenantB = tenantWithMember(subjectB);
    String tokenA = token(subjectA);
    String tokenB = token(subjectB);
    registerEcho(tokenA, tenantA);

    JsonNode first = createRun(tokenA, tenantA, "AUTONOMOUS", "k-iso");
    JsonNode replay = createRun(tokenA, tenantA, "AUTONOMOUS", "k-iso");
    assertEquals(first.get("id").asText(), replay.get("id").asText());

    mvc.perform(
            get("/api/v1/agents/runs/" + first.get("id").asText())
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isNotFound());

    mvc.perform(
            get("/api/v1/agents/definitions")
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(0));
    assertNotEquals(tenantA, tenantB);
  }

  @Test
  void auditChainRecordsTheRunLifecycle() throws Exception {
    String subject = "agent-audit-" + UUID.randomUUID();
    UUID tenantId = tenantWithMember(subject);
    String token = token(subject);
    registerEcho(token, tenantId);
    JsonNode run = createRun(token, tenantId, "AUTONOMOUS", "k-audit");
    decide(
        memberToken(tenantId, "admin"), tenantId, pendingApprovalId(token, tenantId), "APPROVED");

    Integer events =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action LIKE"
                + " 'AGENT_%'",
            Integer.class, tenantId.toString());
    // definition registered (M3.26), created, read executed, write executed, approval
    // requested, approval decided, sensitive executed, run succeeded
    assertEquals(8, events);
    assertEquals(run.get("state").asText(), "WAITING_APPROVAL");
  }
}
