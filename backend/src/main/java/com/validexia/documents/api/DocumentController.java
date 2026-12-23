package com.validexia.documents.api;

import com.validexia.documents.application.DocumentData;
import com.validexia.documents.application.DocumentService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.RequestContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Documents endpoints (migrations V13 + V24, M3.12). Everything is scoped to the caller's
 * per-request tenant — the {@code X-Tenant-Id} header verified by the authentication filter — so
 * there is no cross-tenant view and no public or unauthenticated download. Responses carry metadata
 * and checksums only: storage keys and filesystem paths never leave the server.
 *
 * <p>Bytes live in local development storage when explicitly configured (see {@code GET
 * /storage-status}); unconfigured storage disables upload/download with an explicit error while
 * metadata and evidence links stay readable.
 *
 * <p>Document content is DATA, never instructions (D8): nothing here interprets a document, and no
 * document text is reflected into a prompt by this layer.
 */
@RestController
@RequestMapping("/api/v1/documents")
public class DocumentController {

  private static final int DEFAULT_LIMIT = 25;
  private static final int MAX_LIMIT = 100;

  private final DocumentService documents;

  public DocumentController(DocumentService documents) {
    this.documents = documents;
  }

  /**
   * Stores an allowlisted file (PDF, plain text, Markdown, CSV — validated by extension, declared
   * media type, and content signature), registers its metadata with a server-computed SHA-256,
   * extracts PDF pages, and marks it {@code Ready}.
   */
  @PostMapping(consumes = "multipart/form-data")
  public DocumentData.View upload(
      @RequestPart("file") @Nullable MultipartFile file,
      @RequestParam(value = "vendorId", required = false) @Nullable UUID vendorId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if (file == null || file.isEmpty()) {
      throw ApiException.validation("a non-empty file is required");
    }
    String fileName = file.getOriginalFilename();
    if (fileName == null || fileName.isBlank()) {
      throw ApiException.validation("a file name is required");
    }
    DocumentData.UploadCommand command;
    try {
      command =
          new DocumentData.UploadCommand(
              fileName, file.getContentType(), file.getSize(), file.getBytes());
    } catch (IOException e) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "UPLOAD_UNREADABLE", "the uploaded file could not be read");
    }
    return documents.upload(tenantId, context.userId(), vendorId, command);
  }

  /**
   * Bounded, filtered list of the tenant's documents (metadata only, never contents). Filters:
   * vendor, file-name substring, media type, uploader, creation window, and evidence-link target.
   */
  @GetMapping
  public DocumentData.PageResult list(
      @RequestParam(value = "vendorId", required = false) @Nullable UUID vendorId,
      @RequestParam(value = "fileName", required = false) @Nullable String fileName,
      @RequestParam(value = "fileType", required = false) @Nullable String fileType,
      @RequestParam(value = "uploadedByUserId", required = false) @Nullable UUID uploadedByUserId,
      @RequestParam(value = "createdFrom", required = false) @Nullable String createdFrom,
      @RequestParam(value = "createdTo", required = false) @Nullable String createdTo,
      @RequestParam(value = "targetType", required = false) @Nullable String targetType,
      @RequestParam(value = "targetId", required = false) @Nullable UUID targetId,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit,
      @RequestParam(value = "offset", required = false) @Nullable Integer offset) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    if ((targetType == null) != (targetId == null)) {
      throw ApiException.validation("targetType and targetId must be supplied together");
    }
    int boundedLimit = limit == null ? DEFAULT_LIMIT : Math.min(Math.max(limit, 1), MAX_LIMIT);
    int boundedOffset = offset == null ? 0 : Math.max(offset, 0);
    DocumentData.ListQuery query =
        new DocumentData.ListQuery(
            vendorId,
            blankToNull(fileName),
            blankToNull(fileType),
            uploadedByUserId,
            parseInstant("createdFrom", createdFrom, false),
            parseInstant("createdTo", createdTo, true),
            targetType,
            targetId,
            boundedLimit,
            boundedOffset);
    return documents.listDocuments(tenantId, context.userId(), query);
  }

  /** Storage capability: configured/mode/warning/limits/types, never a path. */
  @GetMapping("/storage-status")
  public DocumentData.StorageStatus storageStatus() {
    RequestContext.Context context = RequestContext.require();
    requireTenant(context);
    return documents.storageStatus();
  }

  /** Detail with the active evidence-link summary; 404 outside the caller's tenant. */
  @GetMapping("/{documentId}")
  public DocumentData.Detail get(@PathVariable UUID documentId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    return documents.detail(tenantId, context.userId(), documentId);
  }

  /**
   * Authorized download. Always an attachment with {@code nosniff} and a sandboxed CSP, so stored
   * content can never render as active HTML on this origin; the content type comes from the
   * server-recorded media type, downgraded to octet-stream for anything unrecognized.
   */
  @GetMapping("/{documentId}/download")
  public ResponseEntity<byte[]> download(@PathVariable UUID documentId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    DocumentData.Download download = documents.download(tenantId, context.userId(), documentId);
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(safeContentType(download.fileType()));
    headers.setContentLength(download.content().length);
    headers.set(
        HttpHeaders.CONTENT_DISPOSITION,
        "attachment; filename=\""
            + asciiFallback(download.fileName())
            + "\"; filename*=UTF-8''"
            + rfc5987(download.fileName()));
    headers.set("X-Content-Type-Options", "nosniff");
    headers.set("Content-Security-Policy", "default-src 'none'; sandbox");
    headers.setCacheControl("no-store");
    return new ResponseEntity<>(download.content(), headers, HttpStatus.OK);
  }

  /** Returns the extracted page rows, so a caller can cite a page by number. */
  @GetMapping("/{documentId}/pages")
  public List<DocumentData.Page> pages(@PathVariable UUID documentId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    documents.requireDocument(tenantId, context.userId(), documentId);
    return documents.listPages(tenantId, context.userId(), documentId);
  }

  /** Returns the evidence citations drawn from one document. */
  @GetMapping("/{documentId}/evidence")
  public List<DocumentData.Evidence> evidence(@PathVariable UUID documentId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    documents.requireDocument(tenantId, context.userId(), documentId);
    return documents.listEvidence(tenantId, context.userId(), documentId);
  }

  /**
   * Records one evidence citation. The quote and its hash are stored as supplied; the deterministic
   * check that the quote actually appears on the cited page belongs to the assessment slice, which
   * owns findings.
   */
  @PostMapping("/{documentId}/evidence")
  public DocumentData.Evidence createEvidence(
      @PathVariable UUID documentId, @RequestBody EvidenceRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    return documents.createEvidence(
        tenantId,
        context.userId(),
        documentId,
        request.pageId(),
        request.pageNumber(),
        request.quoteText());
  }

  /** Active evidence links from this document to tenant records. */
  @GetMapping("/{documentId}/evidence-links")
  public List<DocumentData.Link> evidenceLinks(@PathVariable UUID documentId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    return documents.activeLinks(tenantId, context.userId(), documentId);
  }

  /**
   * Links this document as evidence for a vendor, arrangement, assessment, or fourth party. Linking
   * records the link only; it never confirms, approves, or changes the target record.
   */
  @PostMapping("/{documentId}/evidence-links")
  public DocumentData.Link createEvidenceLink(
      @PathVariable UUID documentId, @RequestBody EvidenceLinkRequest request) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    return documents.linkEvidence(
        tenantId, context.userId(), documentId, request.targetType(), request.targetId());
  }

  /** Unlinks one evidence link; the document and its other links are preserved. */
  @DeleteMapping("/{documentId}/evidence-links/{linkId}")
  public ResponseEntity<Void> deleteEvidenceLink(
      @PathVariable UUID documentId, @PathVariable UUID linkId) {
    RequestContext.Context context = RequestContext.require();
    UUID tenantId = requireTenant(context);
    documents.unlinkEvidence(tenantId, context.userId(), documentId, linkId);
    return ResponseEntity.noContent().build();
  }

  /** Body for creating one evidence citation. */
  public record EvidenceRequest(
      @Nullable UUID pageId, @Nullable Integer pageNumber, String quoteText) {}

  /** Body for linking a document as evidence. */
  public record EvidenceLinkRequest(String targetType, UUID targetId) {}

  private static MediaType safeContentType(String fileType) {
    return switch (fileType == null ? "" : fileType) {
      case "application/pdf" -> MediaType.APPLICATION_PDF;
      case "text/plain" -> new MediaType("text", "plain", StandardCharsets.UTF_8);
      case "text/markdown" -> new MediaType("text", "markdown", StandardCharsets.UTF_8);
      case "text/csv" -> new MediaType("text", "csv", StandardCharsets.UTF_8);
      default -> MediaType.APPLICATION_OCTET_STREAM;
    };
  }

  /** ASCII-only fallback for the plain {@code filename=} parameter. */
  private static String asciiFallback(String fileName) {
    StringBuilder out = new StringBuilder(fileName.length());
    for (int i = 0; i < fileName.length(); i++) {
      char c = fileName.charAt(i);
      out.append(c >= 0x20 && c < 0x7f && c != '"' && c != '\\' ? c : '_');
    }
    String fallback = out.toString().trim();
    return fallback.isEmpty() ? "document" : fallback;
  }

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static @Nullable Instant parseInstant(
      String field, @Nullable String value, boolean endOfDay) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(value.trim());
    } catch (DateTimeParseException e) {
      // Also accept a bare date (yyyy-mm-dd): start of that UTC day for a lower
      // bound, end of it for an upper bound, so "uploaded to 2026-12-23"
      // includes that whole day.
      try {
        java.time.LocalDate date = java.time.LocalDate.parse(value.trim());
        return endOfDay
            ? date.plusDays(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().minusMillis(1)
            : date.atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
      } catch (DateTimeParseException ignored) {
        throw ApiException.validation(field + " must be an ISO instant or date");
      }
    }
  }

  private static UUID requireTenant(RequestContext.Context context) {
    if (context.tenantId() == null) {
      throw ApiException.validation("X-Tenant-Id header is required for document endpoints");
    }
    return context.tenantId();
  }

  /** RFC 5987 encoding for the {@code filename*} parameter (UTF-8, attr-char set kept). */
  private static String rfc5987(String value) {
    StringBuilder out = new StringBuilder();
    for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xff;
      boolean attrChar =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || "!#$&+-.^_`|~".indexOf(c) >= 0;
      if (attrChar) {
        out.append((char) c);
      } else {
        out.append('%').append(String.format("%02X", c));
      }
    }
    return out.toString();
  }
}
