package com.validexia.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.monitoring.application.MonitoringService;
import com.validexia.platform.errors.ApiException;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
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
 * M3.46 monitoring resume lifecycle (V42): reasoned pause/resume by the monitoring owner or a
 * manager, immutable pause-period history (including legacy pre-V42 pauses), next review recomputed
 * from the resume date with no backdated overdue, terminal target / inactive owner /
 * duplicate-active rechecks, CLOSED never resumes, concurrent resume yields exactly one transition,
 * and foreign tenants see 404.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class MonitoringResumeFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;
  @Autowired MonitoringService monitoring;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private static final JsonMapper json = JsonMapper.builder().build();

  private record Fixture(
      UUID tenantId,
      String manager,
      UUID managerId,
      String owner,
      UUID ownerId,
      String other,
      UUID otherId,
      UUID vendorId) {}

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(), Instant.now(), 60, Map.of("sub", subject, "sid", "s-" + subject));
  }

  private UUID addUser(String subject, UUID tenantId, String role) throws Exception {
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token(subject)));
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, ?)",
        userId,
        tenantId,
        role);
    return userId;
  }

  private Fixture fixture() throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Resume Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String suffix = UUID.randomUUID().toString();
    String manager = "res-manager-" + suffix;
    String owner = "res-owner-" + suffix;
    String other = "res-other-" + suffix;
    UUID managerId = addUser(manager, tenantId, "admin");
    UUID ownerId = addUser(owner, tenantId, "member");
    UUID otherId = addUser(other, tenantId, "member");
    UUID vendorId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.vendors (id, tenant_id, name, code) VALUES (?, ?, 'Acme', ?)",
        vendorId,
        tenantId,
        "V-" + vendorId);
    return new Fixture(tenantId, manager, managerId, owner, ownerId, other, otherId, vendorId);
  }

  private MvcResult call(String path, String subject, UUID tenantId, String body) throws Exception {
    var builder =
        body == null ? get(path) : post(path).contentType(MediaType.APPLICATION_JSON).content(body);
    return mvc.perform(
            builder
                .header("Authorization", "Bearer " + token(subject))
                .header("X-Tenant-Id", tenantId))
        .andReturn();
  }

  private JsonNode ok(String path, String subject, UUID tenantId, String body) throws Exception {
    MvcResult result = call(path, subject, tenantId, body);
    if (result.getResponse().getStatus() != 200) {
      throw new AssertionError(path + " -> " + result.getResponse().getContentAsString());
    }
    return json.readTree(result.getResponse().getContentAsString());
  }

  private int status(String path, String subject, UUID tenantId, String body) throws Exception {
    return call(path, subject, tenantId, body).getResponse().getStatus();
  }

  private JsonNode create(Fixture f) throws Exception {
    return ok(
        "/api/v1/monitoring",
        f.owner(),
        f.tenantId(),
        "{\"targetType\":\"VENDOR\",\"targetId\":\""
            + f.vendorId()
            + "\",\"ownerUserId\":\""
            + f.ownerId()
            + "\",\"cadence\":\"WEEKLY\",\"notes\":null}");
  }

  private String reason(int version, String reason) {
    return "{\"expectedVersion\":" + version + ",\"reason\":\"" + reason + "\"}";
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
  void pauseResumeHistoryDueRecomputeAndAuthority() throws Exception {
    Fixture f = fixture();
    JsonNode record = create(f);
    String id = record.get("id").asText();
    int version = record.get("version").asInt();

    // Reasons are mandatory; a non-owner member has no authority.
    assertEquals(
        400,
        status(
            "/api/v1/monitoring/" + id + "/pause", f.owner(), f.tenantId(), reason(version, " ")));
    assertEquals(
        403,
        status(
            "/api/v1/monitoring/" + id + "/pause",
            f.other(),
            f.tenantId(),
            reason(version, "hold")));
    // Resume from ACTIVE is invalid.
    assertEquals(
        400,
        status(
            "/api/v1/monitoring/" + id + "/resume",
            f.owner(),
            f.tenantId(),
            reason(version, "go")));

    // Make it overdue, then pause: paused is never overdue and a period opens.
    admin.update(
        "UPDATE public.monitoring_records SET next_review_at = CURRENT_DATE - 30 WHERE id = ?",
        UUID.fromString(id));
    JsonNode paused =
        ok(
            "/api/v1/monitoring/" + id + "/pause",
            f.owner(),
            f.tenantId(),
            reason(version, "vendor hold"));
    assertEquals("PAUSED", paused.get("status").asText());
    assertEquals(false, paused.get("overdue").asBoolean());
    JsonNode detail = ok("/api/v1/monitoring/" + id, f.manager(), f.tenantId(), null);
    assertEquals(1, detail.get("pausePeriods").size());
    JsonNode period = detail.get("pausePeriods").get(0);
    assertEquals(false, period.get("legacyPause").asBoolean());
    assertEquals("vendor hold", period.get("pauseReason").asText());
    assertEquals(f.ownerId().toString(), period.get("pausedByUserId").asText());
    assertTrue(period.get("resumedAt").isNull());

    int pausedVersion = paused.get("version").asInt();
    assertEquals(
        400,
        status(
            "/api/v1/monitoring/" + id + "/resume",
            f.owner(),
            f.tenantId(),
            reason(pausedVersion, "")));
    assertEquals(
        403,
        status(
            "/api/v1/monitoring/" + id + "/resume",
            f.other(),
            f.tenantId(),
            reason(pausedVersion, "go")));
    assertEquals(
        409,
        status(
            "/api/v1/monitoring/" + id + "/resume",
            f.owner(),
            f.tenantId(),
            reason(version, "go")));

    JsonNode resumed =
        ok(
            "/api/v1/monitoring/" + id + "/resume",
            f.owner(),
            f.tenantId(),
            reason(pausedVersion, "vendor back"));
    assertEquals("ACTIVE", resumed.get("status").asText());
    assertEquals(false, resumed.get("overdue").asBoolean());
    LocalDate next = LocalDate.parse(resumed.get("nextReviewAt").asText());
    assertTrue(
        next.equals(LocalDate.now().plusDays(7)) || next.equals(LocalDate.now().plusDays(6)),
        "next review one cadence after resume, never backdated: " + next);
    JsonNode after = ok("/api/v1/monitoring/" + id, f.manager(), f.tenantId(), null);
    JsonNode ended = after.get("pausePeriods").get(0);
    assertEquals("vendor back", ended.get("resumeReason").asText());
    assertEquals(f.ownerId().toString(), ended.get("resumedByUserId").asText());
    assertTrue(!ended.get("resumedAt").isNull());
    assertEquals(1, auditCount(f.tenantId(), "MONITORING_RECORD_PAUSED"));
    assertEquals(1, auditCount(f.tenantId(), "MONITORING_RECORD_RESUMED"));

    // History is immutable even for the admin connection's table owner path:
    // the guard refuses rewrites and deletes.
    UUID periodId = UUID.fromString(ended.get("id").asText());
    try {
      admin.update(
          "UPDATE public.monitoring_pause_periods SET pause_reason = 'x' WHERE id = ?", periodId);
      throw new AssertionError("pause history rewrite was allowed");
    } catch (Exception expected) {
      assertTrue(expected.getMessage().contains("immutable"), expected.getMessage());
    }
  }

  @Test
  void closedNeverResumesAndCloseEndsThePeriod() throws Exception {
    Fixture f = fixture();
    JsonNode record = create(f);
    String id = record.get("id").asText();
    JsonNode paused =
        ok(
            "/api/v1/monitoring/" + id + "/pause",
            f.manager(),
            f.tenantId(),
            reason(record.get("version").asInt(), "hold"));
    JsonNode closed =
        ok(
            "/api/v1/monitoring/" + id + "/close",
            f.manager(),
            f.tenantId(),
            reason(paused.get("version").asInt(), "done"));
    assertEquals("CLOSED", closed.get("status").asText());
    assertEquals(
        400,
        status(
            "/api/v1/monitoring/" + id + "/resume",
            f.manager(),
            f.tenantId(),
            reason(closed.get("version").asInt(), "again")));
    JsonNode detail = ok("/api/v1/monitoring/" + id, f.manager(), f.tenantId(), null);
    assertEquals("done", detail.get("pausePeriods").get(0).get("closeReason").asText());
    assertTrue(detail.get("pausePeriods").get(0).get("resumedAt").isNull());
  }

  @Test
  void resumeRechecksDuplicateActiveTerminalTargetAndOwner() throws Exception {
    Fixture f = fixture();
    JsonNode record = create(f);
    String id = record.get("id").asText();
    JsonNode paused =
        ok(
            "/api/v1/monitoring/" + id + "/pause",
            f.owner(),
            f.tenantId(),
            reason(record.get("version").asInt(), "hold"));
    int pausedVersion = paused.get("version").asInt();

    // A replacement ACTIVE record blocks resume with a conflict.
    JsonNode replacement = create(f);
    assertEquals(
        409,
        status(
            "/api/v1/monitoring/" + id + "/resume",
            f.owner(),
            f.tenantId(),
            reason(pausedVersion, "go")));
    ok(
        "/api/v1/monitoring/" + replacement.get("id").asText() + "/close",
        f.manager(),
        f.tenantId(),
        reason(replacement.get("version").asInt(), "replaced in error"));

    // Terminal target blocks resume.
    admin.update("UPDATE public.vendors SET status = 'Terminated' WHERE id = ?", f.vendorId());
    assertEquals(
        400,
        status(
            "/api/v1/monitoring/" + id + "/resume",
            f.owner(),
            f.tenantId(),
            reason(pausedVersion, "go")));
    admin.update("UPDATE public.vendors SET status = 'Active' WHERE id = ?", f.vendorId());

    // Inactive monitoring owner blocks resume until reassigned.
    admin.update(
        "UPDATE public.memberships SET status = 'suspended' WHERE user_id = ? AND tenant_id = ?",
        f.ownerId(),
        f.tenantId());
    assertEquals(
        400,
        status(
            "/api/v1/monitoring/" + id + "/resume",
            f.manager(),
            f.tenantId(),
            reason(pausedVersion, "go")));
    JsonNode detail = ok("/api/v1/monitoring/" + id, f.manager(), f.tenantId(), null);
    int currentVersion = detail.get("record").get("version").asInt();
    MvcResult reassigned =
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch(
                        "/api/v1/monitoring/" + id)
                    .header("Authorization", "Bearer " + token(f.manager()))
                    .header("X-Tenant-Id", f.tenantId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"expectedVersion\":"
                            + currentVersion
                            + ",\"ownerUserId\":\""
                            + f.otherId()
                            + "\",\"cadence\":\"WEEKLY\",\"notes\":null,\"reason\":\"owner suspended\"}"))
            .andReturn();
    assertEquals(
        200, reassigned.getResponse().getStatus(), reassigned.getResponse().getContentAsString());
    int newVersion =
        json.readTree(reassigned.getResponse().getContentAsString()).get("version").asInt();
    JsonNode resumed =
        ok(
            "/api/v1/monitoring/" + id + "/resume",
            f.manager(),
            f.tenantId(),
            reason(newVersion, "go"));
    assertEquals("ACTIVE", resumed.get("status").asText());
  }

  @Test
  void legacyPausedRecordResumesWithHonestHistoryAndForeignIs404() throws Exception {
    Fixture f = fixture();
    UUID legacyId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.monitoring_records (id, tenant_id, target_type, vendor_id,"
            + " owner_user_id, status, cadence, next_review_at, created_by_user_id)"
            + " VALUES (?, ?, 'VENDOR', ?, ?, 'PAUSED', 'MONTHLY', CURRENT_DATE - 90, ?)",
        legacyId,
        f.tenantId(),
        f.vendorId(),
        f.ownerId(),
        f.ownerId());
    JsonNode resumed =
        ok(
            "/api/v1/monitoring/" + legacyId + "/resume",
            f.owner(),
            f.tenantId(),
            reason(1, "back"));
    assertEquals("ACTIVE", resumed.get("status").asText());
    JsonNode detail = ok("/api/v1/monitoring/" + legacyId, f.manager(), f.tenantId(), null);
    JsonNode period = detail.get("pausePeriods").get(0);
    assertEquals(true, period.get("legacyPause").asBoolean());
    assertTrue(period.get("pausedAt").isNull());
    assertTrue(period.get("pauseReason").isNull());
    assertEquals("back", period.get("resumeReason").asText());

    UUID otherTenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Other', ?)",
        otherTenant,
        "t-" + otherTenant);
    String outsider = "res-outsider-" + UUID.randomUUID();
    addUser(outsider, otherTenant, "admin");
    assertEquals(404, status("/api/v1/monitoring/" + legacyId, outsider, otherTenant, null));
    assertEquals(
        404,
        status(
            "/api/v1/monitoring/" + legacyId + "/resume", outsider, otherTenant, reason(2, "go")));
  }

  @Test
  void concurrentResumeProducesExactlyOneTransition() throws Exception {
    Fixture f = fixture();
    JsonNode record = create(f);
    String id = record.get("id").asText();
    JsonNode paused =
        ok(
            "/api/v1/monitoring/" + id + "/pause",
            f.owner(),
            f.tenantId(),
            reason(record.get("version").asInt(), "hold"));
    int pausedVersion = paused.get("version").asInt();
    UUID monitoringId = UUID.fromString(id);

    List<Callable<String>> attempts = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      attempts.add(
          () -> {
            try {
              monitoring.resumeRecord(
                  f.tenantId(), f.managerId(), monitoringId, pausedVersion, "go");
              return "ok";
            } catch (ApiException e) {
              return "rejected:" + e.status().value();
            }
          });
    }
    List<String> results = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(4)) {
      for (var future : pool.invokeAll(attempts)) {
        results.add(future.get());
      }
    }
    assertEquals(1, results.stream().filter("ok"::equals).count(), results.toString());
    assertEquals(1, auditCount(f.tenantId(), "MONITORING_RECORD_RESUMED"));
    JsonNode detail = ok("/api/v1/monitoring/" + id, f.manager(), f.tenantId(), null);
    assertEquals("ACTIVE", detail.get("record").get("status").asText());
    assertEquals(1, detail.get("pausePeriods").size());
    assertTrue(!detail.get("pausePeriods").get(0).get("resumedAt").isNull());
  }
}
