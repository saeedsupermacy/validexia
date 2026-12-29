package com.validexia.dataexport.application;

import com.validexia.audit.AuditService;
import com.validexia.dataexport.infrastructure.TenantDataExportRepository;
import com.validexia.platform.errors.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Owner-only tenant data export (V43, M3.54): a structured JSON bundle of the tenant's records with
 * a manifest (schema version, generated-at, per-section counts, SHA-256 checksum over the sections
 * payload). Authority is enforced twice — the verified tenant role here and the active-owner check
 * inside the database function — and every export is audited with counts and checksum only, never
 * export data. Oversized exports fail explicitly; nothing is truncated.
 *
 * <p>Exclusions are deliberate and listed in the manifest: document file bytes, storage keys,
 * external identity subjects, and any credential/token material.
 */
@Service
public class TenantDataExportService {

  public static final int SCHEMA_VERSION = 1;

  /** Maximum rows per section; a section beyond this refuses the whole export. */
  static final int MAX_ROWS_PER_SECTION = 50_000;

  /** Maximum serialized bundle size (25 MiB); beyond this the export is refused, not truncated. */
  static final int MAX_BUNDLE_BYTES = 25 * 1024 * 1024;

  static final List<String> EXCLUSIONS =
      List.of(
          "document file bytes (metadata and evidence quotes only)",
          "document storage keys",
          "external identity subjects",
          "credentials, tokens and session material",
          "webhook payloads");

  private final TenantDataExportRepository exports;
  private final AuditService audit;
  private final Clock clock;
  private final ObjectMapper json = new ObjectMapper();

  @Autowired
  public TenantDataExportService(TenantDataExportRepository exports, AuditService audit) {
    this(exports, audit, Clock.systemUTC());
  }

  TenantDataExportService(TenantDataExportRepository exports, AuditService audit, Clock clock) {
    this.exports = exports;
    this.audit = audit;
    this.clock = clock;
  }

  /** The assembled bundle plus the facts the controller needs for download headers. */
  public record ExportBundle(String json, String checksumSha256, int totalRecords) {}

  public ExportBundle export(UUID tenantId, UUID userId, @Nullable String tenantRole) {
    if (!"owner".equals(tenantRole)) {
      throw ApiException.forbidden(
          "OWNER_REQUIRED", "Only an active tenant owner may export tenant data");
    }
    String sectionsJson = exports.exportSections(tenantId, userId, MAX_ROWS_PER_SECTION);
    JsonNode sections = json.readTree(sectionsJson);
    Map<String, Integer> counts = new LinkedHashMap<>();
    int total = 0;
    for (String sectionName : sections.propertyNames()) {
      JsonNode section = sections.get(sectionName);
      if (section.isArray()) {
        int count = section.size();
        if (count > MAX_ROWS_PER_SECTION) {
          throw new ApiException(
              HttpStatus.PAYLOAD_TOO_LARGE,
              "EXPORT_TOO_LARGE",
              "Section '"
                  + sectionName
                  + "' exceeds "
                  + MAX_ROWS_PER_SECTION
                  + " records; the export is refused rather than truncated");
        }
        counts.put(sectionName, count);
        total += count;
      }
    }
    String checksum = sha256Hex(json.writeValueAsString(sections));
    ObjectNode manifest = json.createObjectNode();
    manifest.put("schemaVersion", SCHEMA_VERSION);
    manifest.put("tenantId", tenantId.toString());
    manifest.put("generatedAt", Instant.now(clock).toString());
    manifest.put("generatedByUserId", userId.toString());
    manifest.put("totalRecords", total);
    manifest.put("checksumSha256", checksum);
    manifest.set("counts", json.valueToTree(counts));
    manifest.set("exclusions", json.valueToTree(EXCLUSIONS));

    ObjectNode bundle = json.createObjectNode();
    bundle.set("manifest", manifest);
    bundle.set("sections", sections);
    String bundleJson = json.writeValueAsString(bundle);
    if (bundleJson.getBytes(StandardCharsets.UTF_8).length > MAX_BUNDLE_BYTES) {
      throw new ApiException(
          HttpStatus.PAYLOAD_TOO_LARGE,
          "EXPORT_TOO_LARGE",
          "Export bundle exceeds "
              + MAX_BUNDLE_BYTES
              + " bytes; the export is refused rather than truncated");
    }

    Map<String, Object> details = new LinkedHashMap<>();
    details.put("schemaVersion", SCHEMA_VERSION);
    details.put("totalRecords", total);
    details.put("counts", counts);
    details.put("checksumSha256", checksum);
    audit.appendForTenant(
        tenantId,
        userId,
        "TENANT_DATA_EXPORTED",
        "TENANT",
        tenantId.toString(),
        json.writeValueAsString(details));
    return new ExportBundle(bundleJson, checksum, total);
  }

  static String sha256Hex(String value) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
