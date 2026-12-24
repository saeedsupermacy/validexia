package com.validexia.agents;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.validexia.agents.infrastructure.AgentsRepository;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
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

/**
 * M3.26 agent governance: definition registration is owner/admin only (ordinary members list and
 * inspect, non-members get nothing, body-supplied role/actor/tenant never overrides the verified
 * context), denied registrations write no definition and no audit event, successful ones audit
 * atomically, and the by-id approval decision path is tenant-safe with exactly-one concurrent
 * decision and exactly-one audit event.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class AgentGovernanceTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;
  @Autowired AgentsRepository agentsRepository;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(), Instant.now(), 60, Map.of("sub", subject, "sid", "s-" + subject));
  }

  private record Member(UUID tenantId, UUID userId, String token) {}

  private Member member(String subject, String role) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Gov Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    return join(subject, tenantId, role);
  }

  private Member join(String subject, UUID tenantId, String role) throws Exception {
    String token = token(subject);
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk());
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, ?)",
        userId,
        tenantId,
        role);
    return new Member(tenantId, userId, token);
  }

  private void register(Member member, String body, int expected) throws Exception {
    mvc.perform(
            post("/api/v1/agents/definitions")
                .header("Authorization", "Bearer " + member.token())
                .header("X-Tenant-Id", member.tenantId())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().is(expected));
  }

  private long auditCount(UUID tenantId, String action) {
    Long count =
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action = ?",
            Long.class,
            tenantId.toString(),
            action);
    return count == null ? 0 : count;
  }

  @Test
  void memberCannotRegisterButCanListAndDenialWritesNothing() throws Exception {
    Member owner = member("gov-owner-1", "owner");
    Member member = join("gov-member-1", owner.tenantId(), "member");
    String body = "{\"agentKey\":\"foundation.echo\",\"name\":\"Echo\",\"kind\":\"DETERMINISTIC\"}";

    register(member, body, 403);
    // Body-supplied role/actor/tenant claims never override the verified context.
    register(
        member,
        "{\"agentKey\":\"foundation.echo\",\"name\":\"Echo\",\"kind\":\"DETERMINISTIC\","
            + "\"role\":\"owner\",\"tenantRole\":\"owner\",\"actor\":\""
            + owner.userId()
            + "\",\"tenantId\":\""
            + owner.tenantId()
            + "\"}",
        403);

    Long definitions =
        admin.queryForObject(
            "SELECT count(*) FROM public.agent_definitions WHERE tenant_id = ?",
            Long.class,
            owner.tenantId());
    assertEquals(0L, definitions, "denied registration must write no definition");
    assertEquals(
        0L,
        auditCount(owner.tenantId(), "AGENT_DEFINITION_REGISTERED"),
        "denied registration must write no success audit event");

    // The member may still list/inspect.
    mvc.perform(
            get("/api/v1/agents/definitions")
                .header("Authorization", "Bearer " + member.token())
                .header("X-Tenant-Id", member.tenantId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(0));
  }

  @Test
  void ownerAndAdminCanRegisterWithAtomicAudit() throws Exception {
    Member owner = member("gov-owner-2", "owner");
    Member adminMember = join("gov-admin-2", owner.tenantId(), "admin");
    String body = "{\"agentKey\":\"foundation.echo\",\"name\":\"Echo\",\"kind\":\"DETERMINISTIC\"}";

    register(owner, body, 200);
    assertEquals(1L, auditCount(owner.tenantId(), "AGENT_DEFINITION_REGISTERED"));
    String actor =
        admin.queryForObject(
            "SELECT actor_id FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'AGENT_DEFINITION_REGISTERED'",
            String.class,
            owner.tenantId().toString());
    assertEquals(owner.userId().toString(), actor, "audit actor is the verified registrar");

    // Admin re-registering (update path) is the same governed action.
    register(adminMember, body, 200);
    assertEquals(2L, auditCount(owner.tenantId(), "AGENT_DEFINITION_REGISTERED"));
  }

  @Test
  void nonMemberGetsNothing() throws Exception {
    Member owner = member("gov-owner-3", "owner");
    Member outsider = member("gov-outsider-3", "owner");
    mvc.perform(
            post("/api/v1/agents/definitions")
                .header("Authorization", "Bearer " + outsider.token())
                .header("X-Tenant-Id", owner.tenantId())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"agentKey\":\"foundation.echo\",\"name\":\"Echo\","
                        + "\"kind\":\"DETERMINISTIC\"}"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("TENANT_ACCESS_DENIED"));
    assertEquals(0L, auditCount(owner.tenantId(), "AGENT_DEFINITION_REGISTERED"));
  }

  @Test
  void concurrentDecisionsDecideExactlyOnceWithOneAuditCallback() throws Exception {
    Member owner = member("gov-owner-4", "owner");
    UUID tenantId = owner.tenantId();
    agentsRepository.registerDefinition(
        tenantId, owner.userId(), "foundation.echo", "Echo", "", "DETERMINISTIC", "{}");
    UUID runId =
        agentsRepository
            .createRun(
                tenantId, owner.userId(), "foundation.echo", "o", "APPROVAL", "gov-run", "{}")
            .runId();
    UUID taskId =
        agentsRepository.addTask(
            tenantId,
            owner.userId(),
            runId,
            1,
            "foundation.write",
            "ROUTINE_WRITE",
            "{}",
            "gov-t1");
    // Park via the definer path the engine uses: claim then park.
    var claim = agentsRepository.claimTask(tenantId, owner.userId(), runId, taskId, "exec-1", 60);
    assertTrue(claim.claimed());
    UUID approvalId =
        agentsRepository.parkTaskForApproval(
            tenantId, owner.userId(), taskId, "exec-1", claim.attempt(), "needs decision");

    // By-id read: same tenant sees it, foreign tenant and missing id are both absent.
    assertTrue(agentsRepository.getApproval(tenantId, owner.userId(), approvalId).isPresent());
    Member other = member("gov-owner-5", "owner");
    assertTrue(
        agentsRepository.getApproval(other.tenantId(), other.userId(), approvalId).isEmpty(),
        "foreign approval must be indistinguishable from missing");
    assertTrue(agentsRepository.getApproval(tenantId, owner.userId(), UUID.randomUUID()).isEmpty());

    AtomicInteger callbacks = new AtomicInteger();
    AtomicInteger decidedCount = new AtomicInteger();
    int threads = 8;
    CountDownLatch start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(threads)) {
      var futures =
          java.util.stream.IntStream.range(0, threads)
              .mapToObj(
                  i ->
                      pool.submit(
                          () -> {
                            start.await();
                            boolean decided =
                                agentsRepository.decideApproval(
                                    tenantId,
                                    owner.userId(),
                                    approvalId,
                                    i % 2 == 0 ? "APPROVED" : "REJECTED",
                                    "race",
                                    callbacks::incrementAndGet);
                            if (decided) {
                              decidedCount.incrementAndGet();
                            }
                            return decided;
                          }))
              .toList();
      start.countDown();
      for (var future : futures) {
        future.get();
      }
    }
    assertEquals(1, decidedCount.get(), "exactly one concurrent decision wins");
    assertEquals(1, callbacks.get(), "audit callback runs exactly once, for the winner only");
    String state =
        admin.queryForObject(
            "SELECT state FROM public.agent_approvals WHERE id = ?", String.class, approvalId);
    assertTrue("APPROVED".equals(state) || "REJECTED".equals(state));
    // A decided approval cannot flip.
    assertEquals(
        false,
        agentsRepository.decideApproval(
            tenantId, owner.userId(), approvalId, "APPROVED", "flip", callbacks::incrementAndGet));
    assertEquals(1, callbacks.get());
  }
}
