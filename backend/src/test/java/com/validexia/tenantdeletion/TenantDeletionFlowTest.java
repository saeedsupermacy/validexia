package com.validexia.tenantdeletion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.validexia.documents.application.DocumentData.UploadCommand;
import com.validexia.documents.application.DocumentStoragePort;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import com.validexia.tenantdeletion.application.TenantDeletionService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Tenant deletion lifecycle (M3.56): owner-only exact-name request, 30-day grace with member
 * lockout and owner export/cancel, cancellation restoring access, and scheduled purge after grace
 * (storage objects via the adapter first, then hard delete with a minimal tombstone). Synthetic
 * tokens only; storage is a recording fake.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import({TestClerkConfig.class, TenantDeletionFlowTest.FakeStorageConfig.class})
class TenantDeletionFlowTest {

  /** Recording storage fake: every delete succeeds and is remembered. */
  static final List<String> DELETED_KEYS = new CopyOnWriteArrayList<>();

  @TestConfiguration
  static class FakeStorageConfig {
    @Bean
    @Primary
    DocumentStoragePort fakeStorage() {
      return new DocumentStoragePort() {
        public String mode() {
          return "FAKE";
        }

        public String warning() {
          return "";
        }

        public boolean configured() {
          return true;
        }

        public void requireConfigured() {}

        public String validate(UploadCommand upload) {
          return "application/pdf";
        }

        public String store(UUID tenantId, UUID documentId, UploadCommand upload) {
          return "fake-key";
        }

        public byte[] read(UUID tenantId, UUID documentId, String storageKey) {
          return new byte[0];
        }

        public boolean exists(UUID tenantId, UUID documentId, String storageKey) {
          return true;
        }

        public boolean delete(UUID tenantId, UUID documentId, String storageKey) {
          DELETED_KEYS.add(storageKey);
          return true;
        }
      };
    }
  }

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;
  @Autowired TenantDeletionService deletions;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private final ObjectMapper json = new ObjectMapper();

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(), Instant.now(), 120, Map.of("sub", subject, "sid", "s-" + subject));
  }

  private UUID addUser(String subject, UUID tenantId, String role) throws Exception {
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token(subject)))
        .andExpect(status().isOk());
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, ?)",
        userId,
        tenantId,
        role);
    return userId;
  }

  private UUID tenant(String name) {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, ?, ?)",
        tenantId,
        name,
        "t-" + tenantId);
    return tenantId;
  }

  private MvcResult requestDeletion(String subject, UUID tenantId, String name, String reason)
      throws Exception {
    return mvc.perform(
            post("/api/v1/tenants/" + tenantId + "/deletion-requests")
                .header("Authorization", "Bearer " + token(subject))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(Map.of("confirmationName", name, "reason", reason))))
        .andReturn();
  }

  @Test
  void requestGraceLockoutExportCancelAndPurge() throws Exception {
    UUID tenantId = tenant("Delete Me Tenant");
    String suffix = UUID.randomUUID().toString();
    String owner = "del-owner-" + suffix;
    String member = "del-member-" + suffix;
    String foreign = "del-foreign-" + suffix;
    UUID ownerId = addUser(owner, tenantId, "owner");
    addUser(member, tenantId, "member");
    UUID foreignTenant = tenant("Foreign Tenant");
    addUser(foreign, foreignTenant, "owner");
    UUID vendorId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.vendors (id, tenant_id, name, code) VALUES (?, ?, 'Doomed', ?)",
        vendorId,
        tenantId,
        "V-" + vendorId);
    admin.update(
        "INSERT INTO public.documents (tenant_id, vendor_id, file_name, file_type, file_size,"
            + " sha256, storage_key, uploaded_by_user_id)"
            + " VALUES (?, ?, 'soc2.pdf', 'application/pdf', 10, 'abc', 'doomed-key', ?)",
        tenantId,
        vendorId,
        ownerId);

    // Member and foreign owner: indistinguishable 404. Wrong name: validation.
    assertEquals(
        404, requestDeletion(member, tenantId, "Delete Me Tenant", "x").getResponse().getStatus());
    assertEquals(
        404, requestDeletion(foreign, tenantId, "Delete Me Tenant", "x").getResponse().getStatus());
    assertEquals(
        400, requestDeletion(owner, tenantId, "Wrong Name", "x").getResponse().getStatus());

    MvcResult created = requestDeletion(owner, tenantId, "Delete Me Tenant", "closing shop");
    assertEquals(
        201, created.getResponse().getStatus(), created.getResponse().getContentAsString());
    JsonNode body = json.readTree(created.getResponse().getContentAsString());
    assertEquals("PENDING", body.get("status").asText());
    assertTrue(body.get("exportReminder").asText().contains("Export your data"));
    assertTrue(
        Instant.parse(body.get("purgeAfter").asText())
            .isAfter(Instant.now().plusSeconds(29L * 24 * 3600)));

    // Duplicate request conflicts.
    assertEquals(
        409,
        requestDeletion(owner, tenantId, "Delete Me Tenant", "again").getResponse().getStatus());

    // Grace lockout: member and owner blocked from normal surfaces.
    mvc.perform(
            get("/api/v1/vendors")
                .header("Authorization", "Bearer " + token(member))
                .header("X-Tenant-Id", tenantId.toString()))
        .andExpect(status().isForbidden());
    mvc.perform(
            get("/api/v1/vendors")
                .header("Authorization", "Bearer " + token(owner))
                .header("X-Tenant-Id", tenantId.toString()))
        .andExpect(status().isForbidden());
    // Owner export still works during grace; member export does not.
    mvc.perform(
            get("/api/v1/tenant-data-export")
                .header("Authorization", "Bearer " + token(owner))
                .header("X-Tenant-Id", tenantId.toString()))
        .andExpect(status().isOk());
    mvc.perform(
            get("/api/v1/tenant-data-export")
                .header("Authorization", "Bearer " + token(member))
                .header("X-Tenant-Id", tenantId.toString()))
        .andExpect(status().isForbidden());

    // Cancel restores access.
    mvc.perform(
            post("/api/v1/tenants/" + tenantId + "/deletion-requests/cancel")
                .header("Authorization", "Bearer " + token(owner)))
        .andExpect(status().isOk());
    mvc.perform(
            get("/api/v1/vendors")
                .header("Authorization", "Bearer " + token(member))
                .header("X-Tenant-Id", tenantId.toString()))
        .andExpect(status().isOk());

    // Request again, age past grace, purge.
    assertEquals(
        201,
        requestDeletion(owner, tenantId, "Delete Me Tenant", "final").getResponse().getStatus());
    admin.update(
        "UPDATE public.tenant_deletion_requests SET requested_at = now() - interval '31 days',"
            + " purge_after = now() - interval '1 day' WHERE tenant_id = ? AND status = 'PENDING'",
        tenantId);
    // Cancel after grace is refused.
    mvc.perform(
            post("/api/v1/tenants/" + tenantId + "/deletion-requests/cancel")
                .header("Authorization", "Bearer " + token(owner)))
        .andExpect(status().isConflict());

    int purged = deletions.purgeDueTenants();
    assertTrue(purged >= 1);
    assertTrue(DELETED_KEYS.contains("doomed-key"), "storage object not deleted via adapter");
    assertEquals(
        0,
        admin.queryForObject(
            "SELECT count(*) FROM public.tenants WHERE id = ?", Integer.class, tenantId));
    assertEquals(
        0,
        admin.queryForObject(
            "SELECT count(*) FROM public.vendors WHERE tenant_id = ?", Integer.class, tenantId));
    assertEquals(
        0,
        admin.queryForObject(
            "SELECT count(*) FROM public.memberships WHERE tenant_id = ?",
            Integer.class,
            tenantId));
    assertEquals(
        0,
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?",
            Integer.class,
            tenantId.toString()));
    // Tombstone minimal: counts only, no name/reason.
    String tombstone =
        admin.queryForObject(
            "SELECT record_counts::text FROM public.tenant_deletion_tombstones"
                + " WHERE tenant_id = ?",
            String.class,
            tenantId);
    assertTrue(tombstone.contains("vendors"));
    assertTrue(!tombstone.contains("Delete Me"));
    assertTrue(!tombstone.contains("final"));
    // Directory user survives; purge replay is a no-op.
    assertTrue(directory.findUser(owner).isPresent());
    assertEquals(0, deletions.purgeDueTenants());
    // Foreign tenant untouched.
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.tenants WHERE id = ?", Integer.class, foreignTenant));
  }

  @Test
  void concurrentRequestsProduceExactlyOnePending() throws Exception {
    UUID tenantId = tenant("Race Tenant");
    String suffix = UUID.randomUUID().toString();
    String owner = "race-owner-" + suffix;
    UUID ownerId = addUser(owner, tenantId, "owner");
    RequestContext.Context context =
        new RequestContext.Context(
            owner, ownerId, "s-" + owner, Instant.now().plusSeconds(600), tenantId, "owner");
    AtomicInteger successes = new AtomicInteger();
    AtomicInteger conflicts = new AtomicInteger();
    CountDownLatch start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(4)) {
      for (int i = 0; i < 4; i++) {
        pool.submit(
            () -> {
              try {
                start.await();
                deletions.request(context, tenantId, "Race Tenant", "race");
                successes.incrementAndGet();
              } catch (ApiException e) {
                conflicts.incrementAndGet();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return null;
            });
      }
      start.countDown();
    }
    assertEquals(1, successes.get());
    assertEquals(3, conflicts.get());
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.tenant_deletion_requests"
                + " WHERE tenant_id = ? AND status = 'PENDING'",
            Integer.class,
            tenantId));
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.audit_events WHERE tenant_key = ?"
                + " AND action = 'TENANT_DELETION_REQUESTED'",
            Integer.class,
            tenantId.toString()));
  }
}
