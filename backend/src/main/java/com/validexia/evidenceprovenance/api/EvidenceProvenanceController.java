package com.validexia.evidenceprovenance.api;

import com.validexia.evidenceprovenance.application.EvidenceProvenanceData.Provenance;
import com.validexia.evidenceprovenance.application.EvidenceProvenanceService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Evidence issuer/validity provenance endpoints (V41, M3.45), scoped to the caller's verified
 * tenant ({@code X-Tenant-Id}). Any active member records provenance for a document (superseding
 * the prior current record); an independent owner/admin reviews the metadata. Review never claims
 * authenticity or confirms any linked claim. {@code validityStatus} filter surfaces current records
 * only (e.g. EXPIRED).
 */
@RestController
@RequestMapping("/api/v1/evidence-provenance")
public class EvidenceProvenanceController {

  public record RecordRequest(
      @Nullable String issuerType,
      @Nullable String issuerName,
      @Nullable String issuedOn,
      @Nullable String validFrom,
      @Nullable String validUntil,
      @Nullable String scopeLimitations,
      @Nullable String sourceReference) {}

  public record ReviewRequest(@Nullable String note) {}

  private final EvidenceProvenanceService provenance;

  public EvidenceProvenanceController(EvidenceProvenanceService provenance) {
    this.provenance = provenance;
  }

  @GetMapping
  public List<Provenance> list(
      @RequestParam(value = "documentId", required = false) @Nullable UUID documentId,
      @RequestParam(value = "validityStatus", required = false) @Nullable String validityStatus) {
    RequestContext.Context context = RequestContext.require();
    return provenance.list(
        requireTenant(context), context.userId(), documentId, blankToNull(validityStatus));
  }

  @GetMapping("/documents/{documentId}")
  public List<Provenance> history(@PathVariable UUID documentId) {
    RequestContext.Context context = RequestContext.require();
    return provenance.list(requireTenant(context), context.userId(), documentId, null);
  }

  @PostMapping("/documents/{documentId}")
  @ResponseStatus(HttpStatus.CREATED)
  public Provenance record(@PathVariable UUID documentId, @RequestBody RecordRequest request) {
    RequestContext.Context context = RequestContext.require();
    return provenance.record(
        requireTenant(context),
        context.userId(),
        documentId,
        request.issuerType(),
        request.issuerName(),
        parseDate("issuedOn", request.issuedOn()),
        parseDate("validFrom", request.validFrom()),
        parseDate("validUntil", request.validUntil()),
        request.scopeLimitations(),
        request.sourceReference());
  }

  @PostMapping("/{provenanceId}/review")
  public Provenance review(@PathVariable UUID provenanceId, @RequestBody ReviewRequest request) {
    RequestContext.Context context = RequestContext.require();
    return provenance.review(
        requireTenant(context), context.userId(), provenanceId, request.note());
  }

  private static @Nullable LocalDate parseDate(String field, @Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return LocalDate.parse(value.trim());
    } catch (DateTimeParseException e) {
      throw ApiException.validation(field + " must be an ISO date (yyyy-MM-dd)");
    }
  }

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation(
          "X-Tenant-Id header is required for evidence provenance endpoints");
    }
    return context.tenantId();
  }
}
