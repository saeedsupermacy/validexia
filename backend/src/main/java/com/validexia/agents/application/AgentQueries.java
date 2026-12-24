package com.validexia.agents.application;

import com.validexia.agents.infrastructure.AgentsRepository;
import com.validexia.audit.AuditService;
import com.validexia.platform.security.ReviewerRole;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The read/registration side of the agents API, kept separate from the execution engine: the
 * controller talks to this component (and to {@link AgentEngine} for execution), never to the
 * repository directly.
 */
@Component
public class AgentQueries {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final AgentsRepository repository;
  private final AuditService audit;

  public AgentQueries(AgentsRepository repository, AuditService audit) {
    this.repository = repository;
    this.audit = audit;
  }

  /**
   * Registers (or updates) a tenant agent definition. M3.26 governance: only an owner or admin of
   * the tenant may register or administer definitions — an ordinary member may list and inspect but
   * never register. The role is the verified membership role from the request context, never
   * caller-supplied; an absent role fails closed. The registration and its audit event commit
   * atomically; a denied registration writes neither.
   */
  public UUID registerDefinition(
      UUID tenantId,
      UUID userId,
      @Nullable String tenantRole,
      String agentKey,
      String name,
      String description,
      String kind,
      String configJson) {
    ReviewerRole.require(tenantRole);
    return repository.registerDefinition(
        tenantId,
        userId,
        agentKey,
        name,
        description,
        kind,
        configJson,
        definitionId ->
            audit.appendForTenant(
                tenantId,
                userId,
                "AGENT_DEFINITION_REGISTERED",
                "agent_definition",
                definitionId.toString(),
                "{\"agentKey\":\""
                    + jsonEscape(agentKey)
                    + "\",\"kind\":\""
                    + jsonEscape(kind)
                    + "\",\"actorRole\":\""
                    + jsonEscape(tenantRole)
                    + "\"}"));
  }

  private static String jsonEscape(@Nullable String value) {
    return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  public List<AgentData.Definition> listDefinitions(UUID tenantId, UUID userId) {
    return repository.listDefinitions(tenantId, userId).stream()
        .map(AgentData.Definition::from)
        .toList();
  }

  public List<AgentData.Run> listRuns(UUID tenantId, UUID userId) {
    return listRuns(tenantId, userId, null, null);
  }

  /**
   * Lists the tenant's runs, optionally narrowed to one agent and/or to the runs whose context
   * names one vendor (the {@code vendorId} member the vendor.intelligence agent's runs carry). The
   * repository read is already tenant-scoped by the V6 fail-closed guard, so filtering here can
   * only narrow the caller's own tenant's runs — it can never widen them. A run whose context is
   * missing or malformed simply does not match a vendor filter.
   */
  public List<AgentData.Run> listRuns(
      UUID tenantId, UUID userId, @Nullable String agentKey, @Nullable UUID vendorId) {
    return repository.listRuns(tenantId, userId).stream()
        .map(AgentData.Run::from)
        .filter(run -> agentKey == null || agentKey.equals(run.agentKey()))
        .filter(run -> vendorId == null || vendorId.equals(contextVendorId(run.contextJson())))
        .toList();
  }

  private static @Nullable UUID contextVendorId(@Nullable String contextJson) {
    if (contextJson == null || contextJson.isBlank()) {
      return null;
    }
    try {
      JsonNode vendor = MAPPER.readTree(contextJson).path("vendorId");
      return vendor.isTextual() ? UUID.fromString(vendor.asText()) : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  public List<AgentData.Task> listTasks(UUID tenantId, UUID userId, UUID runId) {
    return repository.listTasks(tenantId, userId, runId).stream()
        .map(AgentData.Task::from)
        .toList();
  }

  public List<AgentData.Approval> listApprovals(
      UUID tenantId, UUID userId, @Nullable String state) {
    return repository.listApprovals(tenantId, userId, state).stream()
        .map(AgentData.Approval::from)
        .toList();
  }
}
