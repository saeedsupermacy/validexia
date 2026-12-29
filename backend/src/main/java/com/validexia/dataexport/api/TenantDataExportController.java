package com.validexia.dataexport.api;

import com.validexia.dataexport.application.TenantDataExportService;
import com.validexia.dataexport.application.TenantDataExportService.ExportBundle;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant data export endpoint (V43, M3.54), scoped to the caller's verified tenant ({@code
 * X-Tenant-Id}). Active owners only; the bundle downloads as a JSON attachment and the export is
 * audited. Draws from the strict export rate-limit bucket.
 */
@RestController
@RequestMapping("/api/v1/tenant-data-export")
public class TenantDataExportController {

  private final TenantDataExportService exports;

  public TenantDataExportController(TenantDataExportService exports) {
    this.exports = exports;
  }

  @GetMapping
  public ResponseEntity<byte[]> export() {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    ExportBundle bundle = exports.export(tenantId, context.userId(), context.tenantRole());
    String filename =
        "validexia-tenant-export-" + tenantId + "-" + LocalDate.now(ZoneOffset.UTC) + ".json";
    return ResponseEntity.ok()
        .contentType(MediaType.APPLICATION_JSON)
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename(filename).build().toString())
        .header("X-Export-Checksum-Sha256", bundle.checksumSha256())
        .body(bundle.json().getBytes(StandardCharsets.UTF_8));
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for tenant data export");
    }
    return context.tenantId();
  }
}
