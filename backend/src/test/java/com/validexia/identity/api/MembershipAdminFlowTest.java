package com.validexia.identity.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.validexia.identity.application.MembershipAdminService;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Membership administration (M3.43): an active owner lists members and changes roles,
 * suspends/reactivates, or removes memberships, with self-action and last-active-owner safeguards
 * enforced in the database. Admin/member/suspended/foreign access is an indistinguishable 404.
 * Synthetic tokens only; no live Clerk, no email.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class MembershipAdminFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;
  @Autowired MembershipAdminService members;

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

  private record Member(String subject, String token, UUID membershipId) {}

  private Owner newOwner() throws Exception {
    String subject = "user_owner_" + UUID.randomUUID();
    String token = token(subject);
    MvcResult result =
        mvc.perform(
                post("/api/v1/tenants/bootstrap")
                    .header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"Admin Workspace\"}"))
            .andExpect(status().isCreated())
            .andReturn();
    UUID tenantId =
        UUID.fromString(
            json.readTree(result.getResponse().getContentAsString()).path("tenantId").asText());
    return new Owner(subject, token, tenantId);
  }

  private Member inviteAndAccept(Owner owner) throws Exception {
    String subject = "user_member_" + UUID.randomUUID();
    MvcResult invited =
        mvc.perform(
                post("/api/v1/tenants/" + owner.tenantId() + "/invitations")
                    .header("Authorization", "Bearer " + owner.token())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"inviteeSubject\":\"" + subject + "\"}"))
            .andExpect(status().isCreated())
            .andReturn();
    UUID invitationId =
        UUID.fromString(
            json.readTree(invited.getResponse().getContentAsString())
                .path("invitationId")
                .asText());
    String memberToken = token(subject);
    mvc.perform(
            post("/api/v1/invitations/" + invitationId + "/accept")
                .header("Authorization", "Bearer " + memberToken))
        .andExpect(status().isOk());
    return new Member(subject, memberToken, membershipId(owner.tenantId(), subject));
  }

  private UUID membershipId(UUID tenantId, String subject) {
    return admin.queryForObject(
        "SELECT m.id FROM public.memberships m JOIN public.users u ON u.id = m.user_id"
            + " WHERE m.tenant_id = ? AND u.external_subject = ?",
        UUID.class,
        tenantId,
        subject);
  }

  private String membersPath(UUID tenantId) {
    return "/api/v1/tenants/" + tenantId + "/members";
  }

  private MvcResult changeRole(Owner owner, UUID membershipId, String role) throws Exception {
    return mvc.perform(
            patch(membersPath(owner.tenantId()) + "/" + membershipId + "/role")
                .header("Authorization", "Bearer " + owner.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"" + role + "\"}"))
        .andReturn();
  }

  private int auditCount(UUID tenantId, String action) {
    return admin.queryForObject(
        "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action = ?",
        Integer.class,
        tenantId.toString(),
        action);
  }

  @Test
  void ownerAdministersFullLifecycleAndRemovedMemberLosesAccessImmediately() throws Exception {
    Owner owner = newOwner();
    Member member = inviteAndAccept(owner);

    // List: owner first with self/bootstrap flags, member second, no email leak.
    MvcResult listed =
        mvc.perform(
                get(membersPath(owner.tenantId()))
                    .header("Authorization", "Bearer " + owner.token()))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode list = json.readTree(listed.getResponse().getContentAsString());
    assertEquals(2, list.size());
    assertEquals(owner.subject(), list.get(0).path("subject").asText());
    assertTrue(list.get(0).path("self").asBoolean());
    assertTrue(list.get(0).path("bootstrapOwner").asBoolean());
    assertEquals(member.subject(), list.get(1).path("subject").asText());
    assertEquals("member", list.get(1).path("role").asText());
    assertTrue(!listed.getResponse().getContentAsString().contains("email"));

    // Role changes across the existing taxonomy; same-role is a no-op with no audit.
    assertEquals(
        400, changeRole(owner, member.membershipId(), "superuser").getResponse().getStatus());
    MvcResult noop = changeRole(owner, member.membershipId(), "member");
    assertEquals(200, noop.getResponse().getStatus());
    assertEquals(
        false, json.readTree(noop.getResponse().getContentAsString()).path("changed").asBoolean());
    assertEquals(200, changeRole(owner, member.membershipId(), "admin").getResponse().getStatus());
    assertEquals(200, changeRole(owner, member.membershipId(), "owner").getResponse().getStatus());
    assertEquals(200, changeRole(owner, member.membershipId(), "member").getResponse().getStatus());
    assertEquals(3, auditCount(owner.tenantId(), "TENANT_MEMBER_ROLE_CHANGED"));

    // Suspend: data path denied immediately; reactivate restores it.
    mvc.perform(
            post(membersPath(owner.tenantId()) + "/" + member.membershipId() + "/suspend")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("suspended"))
        .andExpect(jsonPath("$.changed").value(true));
    mvc.perform(
            get("/api/v1/vendors")
                .header("Authorization", "Bearer " + member.token())
                .header("X-Tenant-Id", owner.tenantId()))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(membersPath(owner.tenantId()) + "/" + member.membershipId() + "/suspend")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.changed").value(false));
    mvc.perform(
            post(membersPath(owner.tenantId()) + "/" + member.membershipId() + "/reactivate")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("active"));
    mvc.perform(
            get("/api/v1/vendors")
                .header("Authorization", "Bearer " + member.token())
                .header("X-Tenant-Id", owner.tenantId()))
        .andExpect(status().isOk());
    assertEquals(1, auditCount(owner.tenantId(), "TENANT_MEMBER_SUSPENDED"));
    assertEquals(1, auditCount(owner.tenantId(), "TENANT_MEMBER_REACTIVATED"));

    // Remove: access ends immediately, directory user survives, re-invite works.
    mvc.perform(
            delete(membersPath(owner.tenantId()) + "/" + member.membershipId())
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.previousRole").value("member"))
        .andExpect(jsonPath("$.revokedPendingInvitations").value(0));
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + member.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.memberships").isEmpty());
    mvc.perform(
            get("/api/v1/vendors")
                .header("Authorization", "Bearer " + member.token())
                .header("X-Tenant-Id", owner.tenantId()))
        .andExpect(status().isForbidden());
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.users WHERE external_subject = ?",
            Integer.class,
            member.subject()));
    assertEquals(1, auditCount(owner.tenantId(), "TENANT_MEMBER_REMOVED"));
    mvc.perform(
            delete(membersPath(owner.tenantId()) + "/" + member.membershipId())
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isNotFound());
  }

  @Test
  void selfLockoutAndNonOwnerAccessAreRefused() throws Exception {
    Owner owner = newOwner();
    Member member = inviteAndAccept(owner);
    UUID ownerMembership = membershipId(owner.tenantId(), owner.subject());

    // Self demote/suspend/remove are blocked entirely.
    assertEquals(409, changeRole(owner, ownerMembership, "member").getResponse().getStatus());
    mvc.perform(
            post(membersPath(owner.tenantId()) + "/" + ownerMembership + "/suspend")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isConflict());
    mvc.perform(
            delete(membersPath(owner.tenantId()) + "/" + ownerMembership)
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isConflict());
    assertEquals(
        "owner:active",
        admin.queryForObject(
            "SELECT role || ':' || status FROM public.memberships WHERE id = ?",
            String.class,
            ownerMembership));

    // Ordinary member and admin both get indistinguishable 404 everywhere.
    for (String actorToken : List.of(member.token())) {
      mvc.perform(
              get(membersPath(owner.tenantId())).header("Authorization", "Bearer " + actorToken))
          .andExpect(status().isNotFound());
      mvc.perform(
              patch(membersPath(owner.tenantId()) + "/" + ownerMembership + "/role")
                  .header("Authorization", "Bearer " + actorToken)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"role\":\"member\"}"))
          .andExpect(status().isNotFound());
      mvc.perform(
              delete(membersPath(owner.tenantId()) + "/" + ownerMembership)
                  .header("Authorization", "Bearer " + actorToken))
          .andExpect(status().isNotFound());
    }
    assertEquals(200, changeRole(owner, member.membershipId(), "admin").getResponse().getStatus());
    mvc.perform(
            get(membersPath(owner.tenantId())).header("Authorization", "Bearer " + member.token()))
        .andExpect(status().isNotFound());
    mvc.perform(
            post(membersPath(owner.tenantId()) + "/" + ownerMembership + "/suspend")
                .header("Authorization", "Bearer " + member.token()))
        .andExpect(status().isNotFound());

    // Foreign owner and nonexistent tenant/member are the same 404.
    Owner foreign = newOwner();
    mvc.perform(
            get(membersPath(owner.tenantId())).header("Authorization", "Bearer " + foreign.token()))
        .andExpect(status().isNotFound());
    mvc.perform(
            delete(membersPath(owner.tenantId()) + "/" + member.membershipId())
                .header("Authorization", "Bearer " + foreign.token()))
        .andExpect(status().isNotFound());
    mvc.perform(
            get(membersPath(UUID.randomUUID())).header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isNotFound());
    mvc.perform(
            delete(membersPath(owner.tenantId()) + "/" + UUID.randomUUID())
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isNotFound());
    mvc.perform(get(membersPath(owner.tenantId()))).andExpect(status().isUnauthorized());

    // Suspended owner actor is denied too.
    Member second = inviteAndAccept(owner);
    assertEquals(200, changeRole(owner, second.membershipId(), "owner").getResponse().getStatus());
    mvc.perform(
            post(membersPath(owner.tenantId()) + "/" + second.membershipId() + "/suspend")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isOk());
    mvc.perform(
            get(membersPath(owner.tenantId())).header("Authorization", "Bearer " + second.token()))
        .andExpect(status().isNotFound());
    // A suspended (non-active) owner may be demoted: the active-owner floor is intact.
    assertEquals(200, changeRole(owner, second.membershipId(), "member").getResponse().getStatus());
  }

  @Test
  void concurrentMutualDemotionLeavesExactlyOneActiveOwner() throws Exception {
    Owner owner = newOwner();
    Member second = inviteAndAccept(owner);
    assertEquals(200, changeRole(owner, second.membershipId(), "owner").getResponse().getStatus());
    UUID ownerMembership = membershipId(owner.tenantId(), owner.subject());

    UUID ownerUserId = directory.findUser(owner.subject()).orElseThrow().userId();
    UUID secondUserId = directory.findUser(second.subject()).orElseThrow().userId();
    RequestContext.Context ownerContext =
        new RequestContext.Context(
            owner.subject(), ownerUserId, "sess_a", Instant.now().plusSeconds(120), null, null);
    RequestContext.Context secondContext =
        new RequestContext.Context(
            second.subject(), secondUserId, "sess_b", Instant.now().plusSeconds(120), null, null);
    List<Callable<String>> calls =
        List.of(
            () -> demote(ownerContext, owner.tenantId(), second.membershipId()),
            () -> demote(secondContext, owner.tenantId(), ownerMembership));
    List<String> outcomes = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(2)) {
      List<Future<String>> futures = new ArrayList<>();
      for (Callable<String> call : calls) {
        futures.add(pool.submit(call));
      }
      for (Future<String> future : futures) {
        outcomes.add(future.get());
      }
    }
    assertEquals(1, outcomes.stream().filter("demoted"::equals).count(), outcomes.toString());
    assertEquals(
        1,
        admin.queryForObject(
            "SELECT count(*) FROM public.memberships"
                + " WHERE tenant_id = ? AND role = 'owner' AND status = 'active'",
            Integer.class,
            owner.tenantId()));
    assertEquals(1, auditCount(owner.tenantId(), "TENANT_MEMBER_ROLE_CHANGED") - 1);
  }

  private String demote(RequestContext.Context context, UUID tenantId, UUID membershipId) {
    try {
      members.changeRole(context, tenantId, membershipId, "member");
      return "demoted";
    } catch (ApiException e) {
      return e.code();
    }
  }

  @Test
  void pendingInvitationsAndInvitedMembershipsAreHandledExplicitly() throws Exception {
    Owner owner = newOwner();
    Member member = inviteAndAccept(owner);
    UUID ownerUserId = directory.findUser(owner.subject()).orElseThrow().userId();

    // Suspended member + pending invitation: accept stays blocked until reactivation.
    mvc.perform(
            post(membersPath(owner.tenantId()) + "/" + member.membershipId() + "/suspend")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isOk());
    UUID pendingId = seedPendingInvitation(owner.tenantId(), member.subject(), ownerUserId);
    mvc.perform(
            post("/api/v1/invitations/" + pendingId + "/accept")
                .header("Authorization", "Bearer " + member.token()))
        .andExpect(status().isConflict());
    mvc.perform(
            post(membersPath(owner.tenantId()) + "/" + member.membershipId() + "/reactivate")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isOk());
    mvc.perform(
            post("/api/v1/invitations/" + pendingId + "/accept")
                .header("Authorization", "Bearer " + member.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.newlyCreated").value(false));

    // Removal revokes a pending invitation so it cannot re-admit the member.
    UUID stalePendingId = seedPendingInvitation(owner.tenantId(), member.subject(), ownerUserId);
    mvc.perform(
            delete(membersPath(owner.tenantId()) + "/" + member.membershipId())
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.revokedPendingInvitations").value(1));
    assertEquals(
        "REVOKED",
        admin.queryForObject(
            "SELECT status FROM public.tenant_member_invitations WHERE id = ?",
            String.class,
            stalePendingId));
    mvc.perform(
            post("/api/v1/invitations/" + stalePendingId + "/accept")
                .header("Authorization", "Bearer " + member.token()))
        .andExpect(status().isConflict());

    // 'invited' memberships: suspend/reactivate conflict, removal works.
    String invitedSubject = "user_invited_" + UUID.randomUUID();
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token(invitedSubject)))
        .andExpect(status().isOk());
    UUID invitedUserId = directory.findUser(invitedSubject).orElseThrow().userId();
    UUID invitedMembership = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.memberships (id, user_id, tenant_id, role, status)"
            + " VALUES (?, ?, ?, 'member', 'invited')",
        invitedMembership,
        invitedUserId,
        owner.tenantId());
    mvc.perform(
            post(membersPath(owner.tenantId()) + "/" + invitedMembership + "/suspend")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isConflict());
    mvc.perform(
            post(membersPath(owner.tenantId()) + "/" + invitedMembership + "/reactivate")
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isConflict());
    mvc.perform(
            delete(membersPath(owner.tenantId()) + "/" + invitedMembership)
                .header("Authorization", "Bearer " + owner.token()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.previousStatus").value("invited"));
  }

  private UUID seedPendingInvitation(UUID tenantId, String subject, UUID invitedBy) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenant_member_invitations"
            + " (id, tenant_id, invitee_subject, invited_by_user_id, role, status, expires_at)"
            + " VALUES (?, ?, ?, ?, 'member', 'PENDING', now() + interval '7 days')",
        id,
        tenantId,
        subject,
        invitedBy);
    return id;
  }
}
