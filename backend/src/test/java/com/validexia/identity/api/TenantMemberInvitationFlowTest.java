package com.validexia.identity.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.validexia.identity.application.InvitationService;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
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
import java.util.concurrent.Future;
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
 * Tenant member invitations (M3.42): an active owner invites an exact Clerk subject, only that
 * independently authenticated subject can accept (ordinary member, never elevated), and the invited
 * second member can then verify a control assessment the owner recorded — the product path the
 * M3.32 assessor != verifier rule was missing. Synthetic tokens only; no live Clerk, no email.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class TenantMemberInvitationFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;
  @Autowired InvitationService invitations;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();
  private final ObjectMapper json = new ObjectMapper();

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(),
        Instant.now(),
        120,
        Map.of("sub", subject, "sid", "sess_" + UUID.randomUUID()));
  }

  private record Owner(String subject, String token, UUID tenantId) {}

  private Owner newOwner() throws Exception {
    String subject = "user_owner_" + UUID.randomUUID();
    String token = token(subject);
    MvcResult result =
        mvc.perform(
                post("/api/v1/tenants/bootstrap")
                    .header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"Invite Workspace\"}"))
            .andExpect(status().isCreated())
            .andReturn();
    UUID tenantId =
        UUID.fromString(
            json.readTree(result.getResponse().getContentAsString()).path("tenantId").asText());
    return new Owner(subject, token, tenantId);
  }

  private MvcResult invite(Owner owner, String inviteeSubject) throws Exception {
    return mvc.perform(
            post("/api/v1/tenants/" + owner.tenantId() + "/invitations")
                .header("Authorization", "Bearer " + owner.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"inviteeSubject\":\"" + inviteeSubject + "\"}"))
        .andReturn();
  }

  private UUID inviteOk(Owner owner, String inviteeSubject) throws Exception {
    MvcResult result = invite(owner, inviteeSubject);
    assertEquals(201, result.getResponse().getStatus(), result.getResponse().getContentAsString());
    JsonNode body = json.readTree(result.getResponse().getContentAsString());
    assertEquals("member", body.path("role").asText());
    assertEquals("PENDING", body.path("state").asText());
    return UUID.fromString(body.path("invitationId").asText());
  }

  private int auditCount(UUID tenantId, String action) {
    return admin.queryForObject(
        "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action = ?",
        Integer.class,
        tenantId.toString(),
        action);
  }

  @Test
  void ownerInvitesExactSubjectAcceptsAsMemberAndAuditsAtomically() throws Exception {
    Owner owner = newOwner();
    String invitee = "user_invitee_" + UUID.randomUUID();

    UUID invitationId = inviteOk(owner, invitee);
    // Inviting creates no directory record and proves nothing about the subject.
    assertEquals(
        0,
        admin.queryForObject(
            "SELECT count(*) FROM public.users WHERE external_subject = ?",
            Integer.class,
            invitee));
    // Duplicate pending and self-invite are refused deterministically.
    assertEquals(409, invite(owner, invitee).getResponse().getStatus());
    assertEquals(400, invite(owner, owner.subject()).getResponse().getStatus());
    assertEquals(400, invite(owner, "  ").getResponse().getStatus());
    assertEquals(400, invite(owner, "has space").getResponse().getStatus());
    // An elevated role in the body is ignored: the grant is always ordinary member.
    String third = "user_invitee_" + UUID.randomUUID();
    MvcResult elevated =
        mvc.perform(
                post("/api/v1/tenants/" + owner.tenantId() + "/invitations")
                    .header("Authorization", "Bearer " + owner.token())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"inviteeSubject\":\"" + third + "\",\"role\":\"owner\"}"))
            .andReturn();
    assertEquals(201, elevated.getResponse().getStatus());
    assertEquals(
        "member", json.readTree(elevated.getResponse().getContentAsString()).path("role").asText());

    // Owner lists; a different subject cannot accept, even naming the invitee in the body.
    mvc.perform(
            get("/api/v1/tenants/" + owner.tenantId() + "/invitations")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].state").value("PENDING"));
    String strangerToken = token("user_stranger_" + UUID.randomUUID());
    mvc.perform(
            post("/api/v1/invitations/" + invitationId + "/accept")
                .header("Authorization", "Bearer " + strangerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"inviteeSubject\":\"" + invitee + "\",\"subject\":\"" + invitee + "\"}"))
        .andExpect(status().isNotFound());
    mvc.perform(post("/api/v1/invitations/" + invitationId + "/accept"))
        .andExpect(status().isUnauthorized());

    // Exact subject accepts: ordinary active member, one membership, audit appended.
    String inviteeToken = token(invitee);
    mvc.perform(
            post("/api/v1/invitations/" + invitationId + "/accept")
                .header("Authorization", "Bearer " + inviteeToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tenantId").value(owner.tenantId().toString()))
        .andExpect(jsonPath("$.role").value("member"))
        .andExpect(jsonPath("$.newlyCreated").value(true));
    assertEquals(
        "member:active",
        admin.queryForObject(
            "SELECT m.role || ':' || m.status FROM public.memberships m"
                + " JOIN public.users u ON u.id = m.user_id WHERE u.external_subject = ?",
            String.class,
            invitee));
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + inviteeToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.memberships[0].role").value("member"))
        .andExpect(jsonPath("$.memberships[0].status").value("active"));
    // Repeat accept conflicts; exactly one membership and one acceptance audit exist.
    mvc.perform(
            post("/api/v1/invitations/" + invitationId + "/accept")
                .header("Authorization", "Bearer " + inviteeToken))
        .andExpect(status().isConflict());
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.memberships m JOIN public.users u ON u.id = m.user_id"
                + " WHERE u.external_subject = ?",
            Integer.class,
            invitee));
    assertEquals(2, auditCount(owner.tenantId(), "TENANT_MEMBER_INVITATION_CREATED"));
    assertEquals(1, auditCount(owner.tenantId(), "TENANT_MEMBER_INVITATION_ACCEPTED"));
    // Inviting an existing active member conflicts and changes no role.
    assertEquals(409, invite(owner, invitee).getResponse().getStatus());
  }

  @Test
  void nonOwnerSuspendedAndForeignAccessIsSafeNotFound() throws Exception {
    Owner owner = newOwner();
    String member = "user_member_" + UUID.randomUUID();
    UUID invitationId = inviteOk(owner, member);
    String memberToken = token(member);
    mvc.perform(
            post("/api/v1/invitations/" + invitationId + "/accept")
                .header("Authorization", "Bearer " + memberToken))
        .andExpect(status().isOk());

    String target = "user_target_" + UUID.randomUUID();
    // Ordinary member cannot create, list, or revoke.
    mvc.perform(
            post("/api/v1/tenants/" + owner.tenantId() + "/invitations")
                .header("Authorization", "Bearer " + memberToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"inviteeSubject\":\"" + target + "\"}"))
        .andExpect(status().isNotFound());
    mvc.perform(
            get("/api/v1/tenants/" + owner.tenantId() + "/invitations")
                .header("Authorization", "Bearer " + memberToken))
        .andExpect(status().isNotFound());
    mvc.perform(
            delete("/api/v1/tenants/" + owner.tenantId() + "/invitations/" + invitationId)
                .header("Authorization", "Bearer " + memberToken))
        .andExpect(status().isNotFound());

    // A foreign tenant's owner gets the same 404 against this tenant, as does
    // a nonexistent tenant id — nothing about the tenant is revealed.
    Owner foreign = newOwner();
    mvc.perform(
            post("/api/v1/tenants/" + owner.tenantId() + "/invitations")
                .header("Authorization", "Bearer " + foreign.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"inviteeSubject\":\"" + target + "\"}"))
        .andExpect(status().isNotFound());
    mvc.perform(
            get("/api/v1/tenants/" + UUID.randomUUID() + "/invitations")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isNotFound());

    // Suspended owner membership: create/list/revoke all refuse.
    admin.update(
        "UPDATE public.memberships SET status = 'suspended'"
            + " WHERE tenant_id = ? AND role = 'owner'",
        owner.tenantId());
    assertEquals(404, invite(owner, target).getResponse().getStatus());
    mvc.perform(
            get("/api/v1/tenants/" + owner.tenantId() + "/invitations")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isNotFound());
  }

  @Test
  void revokeExpiryReplacementAndSuspendedMembership() throws Exception {
    Owner owner = newOwner();
    String invitee = "user_invitee_" + UUID.randomUUID();
    UUID invitationId = inviteOk(owner, invitee);

    mvc.perform(
            delete("/api/v1/tenants/" + owner.tenantId() + "/invitations/" + invitationId)
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("REVOKED"));
    mvc.perform(
            delete("/api/v1/tenants/" + owner.tenantId() + "/invitations/" + invitationId)
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isConflict());
    mvc.perform(
            post("/api/v1/invitations/" + invitationId + "/accept")
                .header("Authorization", "Bearer " + token(invitee)))
        .andExpect(status().isConflict());
    assertEquals(1, auditCount(owner.tenantId(), "TENANT_MEMBER_INVITATION_REVOKED"));

    // Revoked is replaceable.
    UUID replacementId = inviteOk(owner, invitee);
    assertTrue(!replacementId.equals(invitationId));

    // An expired pending invitation (seeded past expiry) reads EXPIRED,
    // cannot be accepted, and is superseded by a fresh invitation with an
    // EXPIRED audit transition.
    String stale = "user_stale_" + UUID.randomUUID();
    UUID ownerUserId = directory.findUser(owner.subject()).orElseThrow().userId();
    UUID staleId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenant_member_invitations"
            + " (id, tenant_id, invitee_subject, invited_by_user_id, role, status,"
            + "  created_at, expires_at)"
            + " VALUES (?, ?, ?, ?, 'member', 'PENDING',"
            + "         now() - interval '8 days', now() - interval '1 day')",
        staleId,
        owner.tenantId(),
        stale,
        ownerUserId);
    mvc.perform(
            post("/api/v1/invitations/" + staleId + "/accept")
                .header("Authorization", "Bearer " + token(stale)))
        .andExpect(status().isConflict());
    inviteOk(owner, stale);
    assertEquals(
        "EXPIRED",
        admin.queryForObject(
            "SELECT status FROM public.tenant_member_invitations WHERE id = ?",
            String.class,
            staleId));
    assertEquals(1, auditCount(owner.tenantId(), "TENANT_MEMBER_INVITATION_EXPIRED"));

    // A suspended existing membership blocks acceptance and is never
    // reactivated by an invitation.
    String suspended = "user_suspended_" + UUID.randomUUID();
    String suspendedToken = token(suspended);
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + suspendedToken))
        .andExpect(status().isOk());
    UUID suspendedUserId = directory.findUser(suspended).orElseThrow().userId();
    // Seed the invitation directly: the create path refuses subjects who
    // already hold any membership, so this state arises only if the
    // membership was suspended after the invitation was created.
    UUID suspendedInvitationId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenant_member_invitations"
            + " (id, tenant_id, invitee_subject, invited_by_user_id, role, status, expires_at)"
            + " VALUES (?, ?, ?, ?, 'member', 'PENDING', now() + interval '7 days')",
        suspendedInvitationId,
        owner.tenantId(),
        suspended,
        ownerUserId);
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role, status)"
            + " VALUES (?, ?, 'member', 'suspended')",
        suspendedUserId,
        owner.tenantId());
    mvc.perform(
            post("/api/v1/invitations/" + suspendedInvitationId + "/accept")
                .header("Authorization", "Bearer " + suspendedToken))
        .andExpect(status().isConflict());
    assertEquals(
        "suspended",
        admin.queryForObject(
            "SELECT status FROM public.memberships WHERE user_id = ? AND tenant_id = ?",
            String.class,
            suspendedUserId,
            owner.tenantId()));
  }

  @Test
  void concurrentAcceptCreatesExactlyOneMembershipAndTransition() throws Exception {
    Owner owner = newOwner();
    String invitee = "user_invitee_" + UUID.randomUUID();
    UUID invitationId = inviteOk(owner, invitee);
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token(invitee)))
        .andExpect(status().isOk());
    UUID inviteeUserId = directory.findUser(invitee).orElseThrow().userId();
    RequestContext.Context context =
        new RequestContext.Context(
            invitee, inviteeUserId, "sess_concurrent", Instant.now().plusSeconds(120), null, null);
    Callable<String> call =
        () -> {
          try {
            invitations.accept(context, invitationId);
            return "accepted";
          } catch (ApiException e) {
            return e.code();
          }
        };
    List<Future<String>> futures = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(8)) {
      for (int i = 0; i < 8; i++) {
        futures.add(pool.submit(call));
      }
      List<String> outcomes = new ArrayList<>();
      for (Future<String> future : futures) {
        outcomes.add(future.get());
      }
      assertEquals(1, outcomes.stream().filter("accepted"::equals).count(), outcomes.toString());
      assertEquals(
          7, outcomes.stream().filter("INVITATION_CONFLICT"::equals).count(), outcomes.toString());
    }
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.memberships WHERE user_id = ? AND tenant_id = ?",
            Integer.class,
            inviteeUserId,
            owner.tenantId()));
    assertEquals(1, auditCount(owner.tenantId(), "TENANT_MEMBER_INVITATION_ACCEPTED"));
  }

  @Test
  void invitedSecondMemberCanVerifyControlAssessment() throws Exception {
    Owner owner = newOwner();
    String invitee = "user_verifier_" + UUID.randomUUID();
    UUID invitationId = inviteOk(owner, invitee);

    // Owner records a control assessment; self-verification is rejected.
    MvcResult vendor =
        mvc.perform(
                post("/api/v1/vendors")
                    .header("Authorization", "Bearer " + owner.token())
                    .header("X-Tenant-Id", owner.tenantId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"name\":\"Acme\",\"code\":\"VND-INV-"
                            + UUID.randomUUID()
                            + "\",\"tieringComplete\":false}"))
            .andExpect(status().isOk())
            .andReturn();
    UUID vendorId =
        UUID.fromString(
            json.readTree(vendor.getResponse().getContentAsString()).path("id").asText());
    String controlsPath = "/api/v1/vendors/" + vendorId + "/controls";
    MvcResult control =
        mvc.perform(
                post(controlsPath)
                    .header("Authorization", "Bearer " + owner.token())
                    .header("X-Tenant-Id", owner.tenantId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"domain\":\"IDENTITY_ACCESS_MANAGEMENT\","
                            + "\"controlName\":\"MFA\",\"controlDescription\":\"MFA enforced\"}"))
            .andExpect(status().isOk())
            .andReturn();
    UUID controlId =
        UUID.fromString(
            json.readTree(control.getResponse().getContentAsString()).path("id").asText());
    LocalDate from = LocalDate.now();
    MvcResult assessment =
        mvc.perform(
                post(controlsPath + "/" + controlId + "/assessments")
                    .header("Authorization", "Bearer " + owner.token())
                    .header("X-Tenant-Id", owner.tenantId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"implementationStatus\":\"IMPLEMENTED\","
                            + "\"implementationRationale\":\"implemented\","
                            + "\"effectivenessStatus\":\"EFFECTIVE\","
                            + "\"effectivenessRationale\":\"effective\","
                            + "\"validFrom\":\""
                            + from
                            + "\",\"validUntil\":\""
                            + from.plusMonths(6)
                            + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    UUID assessmentId =
        UUID.fromString(
            json.readTree(assessment.getResponse().getContentAsString()).path("id").asText());
    String verificationPath =
        controlsPath + "/" + controlId + "/assessments/" + assessmentId + "/verification";
    mvc.perform(
            post(verificationPath)
                .header("Authorization", "Bearer " + owner.token())
                .header("X-Tenant-Id", owner.tenantId())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"VERIFIED\",\"rationale\":\"self review\"}"))
        .andExpect(status().isBadRequest());

    // The invited member accepts, then verifies as the different second member.
    String inviteeToken = token(invitee);
    mvc.perform(
            post("/api/v1/invitations/" + invitationId + "/accept")
                .header("Authorization", "Bearer " + inviteeToken))
        .andExpect(status().isOk());
    mvc.perform(
            post(verificationPath)
                .header("Authorization", "Bearer " + inviteeToken)
                .header("X-Tenant-Id", owner.tenantId())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"VERIFIED\",\"rationale\":\"reviewed the basis\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.derivedState").value("CURRENT"));
  }
}
