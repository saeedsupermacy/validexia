package com.validexia.arrangements;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.validexia.arrangements.application.ArrangementData;
import com.validexia.arrangements.application.ArrangementService;
import com.validexia.arrangements.infrastructure.ArrangementsRepository;
import com.validexia.audit.AuditService;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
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
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The arrangement write and its audit event are atomic: when the audit append fails, the create or
 * update rolls back with it, so the register never holds a mutation its audit chain does not
 * record. The failure is injected with an {@link AuditService} whose append always throws; the
 * success path (exactly one event per mutation) is covered by {@link ArrangementFlowTest}.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class ArrangementAuditAtomicityTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;
  @Autowired ArrangementsRepository repository;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager transactionManager;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private final ObjectMapper json = new ObjectMapper();

  /** An audit service whose append always fails, as if the audit store were unavailable. */
  private AuditService failingAudit() {
    return new AuditService(jdbc, transactionManager) {
      @Override
      public void appendForTenant(
          UUID tenantId,
          UUID actorUserId,
          String action,
          String entityType,
          String entityId,
          String detailsJson) {
        throw new IllegalStateException("audit append unavailable (test double)");
      }
    };
  }

  private ArrangementService serviceWith(AuditService auditService) {
    return new ArrangementService(repository, auditService, transactionManager);
  }

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(), Instant.now(), 60, Map.of("sub", subject, "sid", "s-" + subject));
  }

  /** Creates a tenant and a provisioned admin member; returns the tenant id. */
  private UUID tenantWithMember(String subject) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Arrangement Tenant', ?)",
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

  private UUID userId(String subject) {
    return directory.findUser(subject).orElseThrow().userId();
  }

  private UUID createVendor(String token, UUID tenantId, String code) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/api/v1/vendors")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"name\":\"CloudScale Infrastructure\",\"code\":\""
                            + code
                            + "\",\"criticality\":\"Tier 1\",\"tieringComplete\":false}"))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode body = json.readTree(result.getResponse().getContentAsString());
    return UUID.fromString(body.get("id").asText());
  }

  private int auditEvents(UUID tenantId, String action) {
    return admin.queryForObject(
        "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action = ?",
        Integer.class,
        tenantId.toString(),
        action);
  }

  @Test
  void createRollsBackWhenTheAuditAppendFails() throws Exception {
    String subject = "arr-atomic-create";
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    UUID userId = userId(subject);
    UUID vendorId = createVendor(token, tenantId, "VND-ATOMIC-C");

    ArrangementService failing = serviceWith(failingAudit());
    assertThrows(
        IllegalStateException.class,
        () ->
            failing.createArrangement(
                tenantId,
                userId,
                vendorId,
                "Cloud hosting",
                "Payments platform",
                null,
                "Material",
                "Failure would strand payments",
                null,
                null,
                null,
                null));

    assertTrue(
        repository.listArrangements(tenantId, userId).isEmpty(),
        "a failed audit append must roll the arrangement create back");
    assertEquals(0, auditEvents(tenantId, "ARRANGEMENT_CREATED"));
  }

  @Test
  void updateRollsBackWhenTheAuditAppendFails() throws Exception {
    String subject = "arr-atomic-update";
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    UUID userId = userId(subject);
    UUID vendorId = createVendor(token, tenantId, "VND-ATOMIC-U");

    ArrangementService working = serviceWith(new AuditService(jdbc, transactionManager));
    UUID arrangementId =
        working.createArrangement(
            tenantId,
            userId,
            vendorId,
            "Cloud hosting",
            "Payments platform",
            null,
            "Material",
            "Failure would strand payments",
            null,
            null,
            null,
            null);
    assertEquals(1, auditEvents(tenantId, "ARRANGEMENT_CREATED"));

    ArrangementService failing = serviceWith(failingAudit());
    assertThrows(
        IllegalStateException.class,
        () ->
            failing.updateArrangement(
                tenantId,
                userId,
                arrangementId,
                vendorId,
                "Cloud hosting",
                "Payments platform",
                null,
                "Not Material",
                "Re-assessed",
                null,
                "Ended",
                null,
                null));

    Optional<ArrangementData> after = repository.getArrangement(tenantId, userId, arrangementId);
    assertTrue(after.isPresent());
    assertEquals("Material", after.get().materiality());
    assertEquals("Active", after.get().status());
    assertEquals(0, auditEvents(tenantId, "ARRANGEMENT_UPDATED"));
  }
}
