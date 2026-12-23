package com.validexia.monitoring.application;

import com.validexia.audit.AuditService;
import com.validexia.monitoring.infrastructure.MonitoringRepository;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Internal risk-event generation (M3.14 allowlist). Source services call this AFTER their mutation
 * and its audit append, inside the same transaction: the generated event, the source change, and
 * both audit rows commit or roll back together. There is no queue, polling, scheduler, or bus.
 *
 * <p>The database function inserts only when an ACTIVE monitoring record exists for the target and
 * is idempotent on the source event key, which is the originating audit event's id ({@code
 * audit:<uuid>}) — one risk event per audited occurrence, safe under retry. When an event is
 * created, a {@code RISK_EVENT_SYSTEM_CREATED} audit row records its provenance in the same
 * transaction. Unsupported mappings (vendor lifecycle, remediation overdue) have no method here and
 * are rejected by the database allowlist as well.
 */
@Service
public class RiskEventRecorder {

  private final MonitoringRepository monitoring;
  private final AuditService audit;
  private final ObjectMapper json = new ObjectMapper();

  public RiskEventRecorder(MonitoringRepository monitoring, AuditService audit) {
    this.monitoring = monitoring;
    this.audit = audit;
  }

  /**
   * Records one allowlisted system event if the target is actively monitored. Returns the new event
   * id, or null when no ACTIVE monitoring record exists for the target or this occurrence was
   * already recorded.
   */
  public @Nullable UUID record(
      UUID tenantId,
      UUID actorUserId,
      String eventType,
      String sourceAction,
      UUID sourceAuditEventId,
      @Nullable String sourceReference,
      String title,
      @Nullable String description,
      String targetType,
      UUID targetId,
      @Nullable UUID monitoringId,
      @Nullable UUID findingId) {
    UUID eventId =
        monitoring.recordSystemEvent(
            tenantId,
            actorUserId,
            eventType,
            sourceAction,
            "audit:" + sourceAuditEventId,
            sourceReference,
            title,
            description,
            targetType,
            targetId,
            monitoringId,
            findingId);
    if (eventId != null) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("eventType", eventType);
      details.put("sourceAction", sourceAction);
      details.put("sourceAuditEventId", sourceAuditEventId.toString());
      details.put("sourceReference", sourceReference);
      details.put("targetType", targetType);
      details.put("targetId", targetId.toString());
      details.put("monitoringId", monitoringId == null ? null : monitoringId.toString());
      details.put("findingId", findingId == null ? null : findingId.toString());
      details.put("severity", "UNASSESSED");
      audit.appendForTenant(
          tenantId,
          actorUserId,
          "RISK_EVENT_SYSTEM_CREATED",
          "risk_event",
          eventId.toString(),
          json.writeValueAsString(details));
    }
    return eventId;
  }
}
