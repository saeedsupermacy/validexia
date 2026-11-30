package com.validexia.agents.application;

import com.validexia.agents.infrastructure.AgentsRepository;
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

  public AgentQueries(AgentsRepository repository) {
    this.repository = repository;
  }

  public UUID registerDefinition(
      UUID tenantId,
      UUID userId,
      String agentKey,
      String name,
      String description,
      String kind,
      String configJson) {
    return repository.registerDefinition(
        tenantId, userId, agentKey, name, description, kind, configJson);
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
