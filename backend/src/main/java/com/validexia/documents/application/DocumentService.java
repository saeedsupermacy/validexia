package com.validexia.documents.application;

import com.validexia.audit.AuditService;
import com.validexia.documents.application.DocumentData.Detail;
import com.validexia.documents.application.DocumentData.Download;
import com.validexia.documents.application.DocumentData.Evidence;
import com.validexia.documents.application.DocumentData.ExtractedPage;
import com.validexia.documents.application.DocumentData.Link;
import com.validexia.documents.application.DocumentData.ListQuery;
import com.validexia.documents.application.DocumentData.PageResult;
import com.validexia.documents.application.DocumentData.StorageStatus;
import com.validexia.documents.application.DocumentData.UploadCommand;
import com.validexia.documents.application.DocumentData.View;
import com.validexia.documents.infrastructure.DocumentStorageService;
import com.validexia.documents.infrastructure.DocumentsRepository;
import com.validexia.documents.infrastructure.PdfPageExtractor;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.tenancy.TenantContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application layer for the documents slice: the API layer talks to this service, never to the
 * repository or the storage adapter directly (architecture rule: controllers do not use data
 * access).
 *
 * <p>Upload sequence (M3.12): authorize (tenant context) → require configured local development
 * storage → validate type/size/signature before anything persists → temp-write, verify, atomic move
 * to an opaque key → persist metadata → extract PDF pages → mark {@code Ready}. Text-family
 * documents (plain text, Markdown, CSV) have no pages: {@code pageCount} stays 0 and they are
 * {@code Ready} once stored. A PDF that cannot be extracted is kept with status {@code Failed} —
 * the bytes and the failure are both audit-relevant — and the caller gets a 422. Only a failure to
 * register metadata removes the stored bytes, because at that point no row references them; if that
 * cleanup also fails the caller gets a safe operational error with no paths or keys.
 *
 * <p>Evidence links (V24) attach a document to a vendor, arrangement, assessment, or fourth party.
 * Linking never confirms, approves, or otherwise changes the target record; unlinking preserves the
 * document and every other link. Link/unlink and their audit appends commit in one transaction,
 * following the access-grant / fourth-party pattern.
 */
@Service
public class DocumentService {

  private static final String PDF_FILE_TYPE = "application/pdf";

  private static final Set<String> TARGET_TYPES =
      Set.of(
          "VENDOR",
          "ARRANGEMENT",
          "ASSESSMENT",
          "FOURTH_PARTY",
          "REMEDIATION_PLAN",
          "RISK_EVENT",
          "MONITORING_RECORD",
          "SCENARIO_DECISION_PACKAGE",
          "OUTCOME_ASSESSMENT");

  private final DocumentsRepository documents;
  private final DocumentStorageService storage;
  private final PdfPageExtractor extractor;
  private final DocumentStorageProperties properties;
  private final AuditService audit;
  private final TransactionTemplate transactions;

  public DocumentService(
      DocumentsRepository documents,
      DocumentStorageService storage,
      PdfPageExtractor extractor,
      DocumentStorageProperties properties,
      AuditService audit,
      PlatformTransactionManager transactionManager) {
    this.documents = documents;
    this.storage = storage;
    this.extractor = extractor;
    this.properties = properties;
    this.audit = audit;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /** Storage capability for the API/UI. Never carries a path. */
  public StorageStatus storageStatus() {
    return new StorageStatus(
        storage.configured(),
        DocumentStorageService.MODE,
        DocumentStorageService.WARNING,
        properties.maxFileSizeBytes(),
        properties.maxPageCount(),
        DocumentStorageService.SUPPORTED_MEDIA_TYPES,
        DocumentStorageService.SUPPORTED_EXTENSIONS);
  }

  public View upload(UUID tenantId, UUID userId, @Nullable UUID vendorId, UploadCommand upload) {
    try {
      storage.requireConfigured();
    } catch (DocumentStorageUnavailableException e) {
      throw storageNotConfigured(e);
    }
    String mediaType;
    String displayName;
    try {
      mediaType = storage.validate(upload);
      displayName = DocumentStorageService.displayFileName(upload.fileName());
    } catch (DocumentUploadException e) {
      throw ApiException.validation(messageOr(e, "the file was rejected"));
    }

    UUID documentId = UUID.randomUUID();
    String storageKey;
    try {
      storageKey = storage.store(tenantId, documentId, upload);
    } catch (DocumentUploadException e) {
      throw ApiException.validation(messageOr(e, "the file was rejected"));
    } catch (DocumentStorageUnavailableException e) {
      throw storageNotConfigured(e);
    }

    UUID id;
    try {
      id =
          documents.createDocument(
              tenantId,
              userId,
              documentId,
              vendorId,
              displayName,
              mediaType,
              upload.content().length,
              sha256Hex(upload.content()),
              storageKey,
              "Processing",
              0,
              userId);
    } catch (DataIntegrityViolationException e) {
      // V14 makes documents.vendor_id a composite foreign key to vendors (tenant_id, id). A vendor
      // that does not exist in this tenant is therefore rejected here instead of being stored as a
      // dangling reference; report it as the client error it is.
      cleanupAfterMetadataFailure(tenantId, documentId, storageKey, e);
      throw ApiException.validation("vendorId does not belong to this tenant");
    } catch (RuntimeException e) {
      cleanupAfterMetadataFailure(tenantId, documentId, storageKey, e);
      throw e;
    }

    if (PDF_FILE_TYPE.equals(mediaType)) {
      try {
        List<ExtractedPage> pages = extractor.extract(upload.content());
        documents.replaceDocumentPages(tenantId, userId, id, pagesJson(pages));
        documents.setDocumentStatus(tenantId, userId, id, "Ready");
      } catch (RuntimeException e) {
        try {
          documents.setDocumentStatus(tenantId, userId, id, "Failed");
        } catch (RuntimeException ignored) {
          // The original failure is the one that matters; the status flip is best effort.
        }
        if (e instanceof PdfPageExtractor.DocumentExtractionException) {
          throw new ApiException(
              HttpStatus.UNPROCESSABLE_ENTITY,
              "DOCUMENT_EXTRACTION_FAILED",
              "The PDF could not be processed: " + e.getMessage());
        }
        throw e;
      }
    } else {
      // Text-family documents have no page extraction: pageCount stays 0, Ready once stored.
      documents.setDocumentStatus(tenantId, userId, id, "Ready");
    }
    return view(requireDocument(tenantId, userId, id));
  }

  /**
   * Metadata registration failed after bytes were stored: remove the bytes so nothing unreferenced
   * remains. A cleanup failure replaces the outcome with a safe operational error (no paths/keys).
   */
  private void cleanupAfterMetadataFailure(
      UUID tenantId, UUID documentId, String storageKey, RuntimeException primary) {
    if (!storage.delete(tenantId, documentId, storageKey)) {
      ApiException failure =
          new ApiException(
              HttpStatus.INTERNAL_SERVER_ERROR,
              "DOCUMENT_STORAGE_CLEANUP_FAILED",
              "the upload could not be registered and its stored file could not be cleaned up; "
                  + "contact the operator");
      failure.addSuppressed(primary);
      throw failure;
    }
  }

  public Optional<DocumentData> getDocument(UUID tenantId, UUID userId, UUID documentId) {
    return documents.getDocument(tenantId, userId, documentId);
  }

  /** Returns the document or throws the 404 the API should surface for a missing document. */
  public DocumentData requireDocument(UUID tenantId, UUID userId, UUID documentId) {
    return documents
        .getDocument(tenantId, userId, documentId)
        .orElseThrow(() -> notFound(documentId));
  }

  public View view(DocumentData document) {
    return View.of(document, DocumentStorageService.MODE);
  }

  /** Detail with the active evidence-link summary. */
  public Detail detail(UUID tenantId, UUID userId, UUID documentId) {
    DocumentData document = requireDocument(tenantId, userId, documentId);
    return Detail.of(
        document, DocumentStorageService.MODE, activeLinks(tenantId, userId, documentId));
  }

  /** Bounded, filtered list. The query's limit/offset are clamped by the controller. */
  public PageResult listDocuments(UUID tenantId, UUID userId, ListQuery query) {
    if (query.targetType() != null && !TARGET_TYPES.contains(query.targetType())) {
      throw ApiException.validation(
          "targetType must be one of VENDOR, ARRANGEMENT, ASSESSMENT, FOURTH_PARTY,"
              + " REMEDIATION_PLAN, RISK_EVENT, MONITORING_RECORD, SCENARIO_DECISION_PACKAGE,"
              + " OUTCOME_ASSESSMENT");
    }
    List<DocumentsRepository.DocumentRow> rows =
        documents.listDocumentsPage(tenantId, userId, query);
    long total;
    if (!rows.isEmpty()) {
      total = rows.get(0).total();
    } else if (query.offset() > 0) {
      // An empty page past the end carries no total; one bounded probe recovers it.
      ListQuery probe =
          new ListQuery(
              query.vendorId(),
              query.fileName(),
              query.fileType(),
              query.uploadedByUserId(),
              query.createdFrom(),
              query.createdTo(),
              query.targetType(),
              query.targetId(),
              1,
              0);
      List<DocumentsRepository.DocumentRow> first =
          documents.listDocumentsPage(tenantId, userId, probe);
      total = first.isEmpty() ? 0 : first.get(0).total();
    } else {
      total = 0;
    }
    return new PageResult(
        rows.stream().map(row -> view(row.document())).toList(),
        total,
        query.limit(),
        query.offset());
  }

  /**
   * Authorized download: the document must belong to the caller's tenant (404 otherwise, so foreign
   * ids are indistinguishable from missing ones), storage must be configured, and the stored bytes
   * must still match the recorded size and SHA-256. A missing or altered file is an explicit
   * unavailable error, never a partial or substituted response.
   */
  public Download download(UUID tenantId, UUID userId, UUID documentId) {
    DocumentData document = requireDocument(tenantId, userId, documentId);
    byte[] content;
    try {
      content = storage.read(tenantId, documentId, document.storageKey());
    } catch (DocumentStorageUnavailableException e) {
      String message = e.getMessage();
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "DOCUMENT_FILE_UNAVAILABLE",
          message == null ? "the stored file is unavailable on this server" : message);
    }
    if (content.length != document.fileSize() || !sha256Hex(content).equals(document.sha256())) {
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "DOCUMENT_FILE_UNAVAILABLE",
          "the stored file does not match its recorded checksum and cannot be downloaded");
    }
    return new Download(document.fileName(), document.fileType(), content);
  }

  /** Active evidence links for one document (unlinked history stays in the table). */
  public List<Link> activeLinks(UUID tenantId, UUID userId, UUID documentId) {
    requireDocument(tenantId, userId, documentId);
    return documents.listLinks(tenantId, userId, documentId).stream()
        .filter(link -> link.unlinkedAt() == null)
        .toList();
  }

  /**
   * Links a document as evidence for a tenant record. This records the link only — it never
   * confirms, approves, or changes the target's materiality, risk, or status.
   */
  public Link linkEvidence(
      UUID tenantId, UUID userId, UUID documentId, String targetType, UUID targetId) {
    if (targetType == null || !TARGET_TYPES.contains(targetType)) {
      throw ApiException.validation(
          "targetType must be one of VENDOR, ARRANGEMENT, ASSESSMENT, FOURTH_PARTY,"
              + " REMEDIATION_PLAN, RISK_EVENT, MONITORING_RECORD, SCENARIO_DECISION_PACKAGE,"
              + " OUTCOME_ASSESSMENT");
    }
    if (targetId == null) {
      throw ApiException.validation("targetId is required");
    }
    UUID linkId =
        inTransaction(
            tenantId,
            userId,
            () -> {
              UUID id = documents.linkEvidence(tenantId, userId, documentId, targetType, targetId);
              audit.appendForTenant(
                  tenantId,
                  userId,
                  "DOCUMENT_EVIDENCE_LINKED",
                  "document",
                  documentId.toString(),
                  "{\"linkId\":\""
                      + id
                      + "\",\"targetType\":\""
                      + targetType
                      + "\",\"targetId\":\""
                      + targetId
                      + "\"}");
              return id;
            });
    return activeLinks(tenantId, userId, documentId).stream()
        .filter(link -> link.id().equals(linkId))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("Evidence link vanished after creation"));
  }

  /**
   * Unlinks one evidence link. The document, its bytes, and every other link are preserved. Returns
   * false when the link was already unlinked (idempotent).
   */
  public boolean unlinkEvidence(UUID tenantId, UUID userId, UUID documentId, UUID linkId) {
    requireDocument(tenantId, userId, documentId);
    boolean belongs =
        documents.listLinks(tenantId, userId, documentId).stream()
            .anyMatch(link -> link.id().equals(linkId));
    if (!belongs) {
      throw new ApiException(
          HttpStatus.NOT_FOUND, "EVIDENCE_LINK_NOT_FOUND", "No evidence link " + linkId);
    }
    return inTransaction(
        tenantId,
        userId,
        () -> {
          boolean unlinked = documents.unlinkEvidence(tenantId, userId, linkId);
          if (unlinked) {
            audit.appendForTenant(
                tenantId,
                userId,
                "DOCUMENT_EVIDENCE_UNLINKED",
                "document",
                documentId.toString(),
                "{\"linkId\":\"" + linkId + "\"}");
          }
          return unlinked;
        });
  }

  public List<DocumentData.Page> listPages(UUID tenantId, UUID userId, UUID documentId) {
    return documents.listDocumentPages(tenantId, userId, documentId);
  }

  public List<Evidence> listEvidence(UUID tenantId, UUID userId, UUID documentId) {
    return documents.listEvidence(tenantId, userId, documentId);
  }

  /**
   * Records one evidence citation against a document the platform successfully read.
   *
   * <p>The document must already belong to the caller's tenant (enforced by {@link
   * #requireDocument}, which also supplies the 404 for a missing or foreign document) and must be
   * {@code Ready}. A document that failed extraction has no pages and no verified text, so a
   * citation against it would be an unverifiable claim stored indistinguishably from a real one.
   * Page anchors are then validated by {@link #validatePageReference}.
   */
  public Evidence createEvidence(
      UUID tenantId,
      UUID userId,
      UUID documentId,
      @Nullable UUID pageId,
      @Nullable Integer pageNumber,
      String quoteText) {
    DocumentData document = requireDocument(tenantId, userId, documentId);
    if (!"Ready".equals(document.processingStatus())) {
      throw ApiException.validation(
          "evidence can only be recorded against a document that is Ready");
    }
    if (quoteText == null || quoteText.isBlank()) {
      throw ApiException.validation("quoteText is required");
    }
    validatePageReference(tenantId, userId, documentId, pageId, pageNumber);
    UUID id =
        documents.createEvidence(
            tenantId,
            userId,
            documentId,
            pageId,
            pageNumber,
            quoteText,
            sha256Hex(quoteText.getBytes(StandardCharsets.UTF_8)));
    if (id == null) {
      throw notFound(documentId);
    }
    return documents.listEvidence(tenantId, userId, documentId).stream()
        .filter(evidence -> evidence.id().equals(id))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("Evidence vanished after creation"));
  }

  /**
   * Rejects an evidence citation whose page anchor does not resolve to a real page of this
   * document. Both fields stay optional — an unanchored citation is legal — but a supplied anchor
   * must exist, and when both are supplied they must name the same page.
   *
   * <p>The document itself was already tenant-checked by {@link #requireDocument}; this reads the
   * page set through the same tenant-scoped repository call, so a page from another tenant or
   * document can never validate.
   */
  private void validatePageReference(
      UUID tenantId,
      UUID userId,
      UUID documentId,
      @Nullable UUID pageId,
      @Nullable Integer pageNumber) {
    if (pageId == null && pageNumber == null) {
      return;
    }
    List<DocumentData.Page> pages = documents.listDocumentPages(tenantId, userId, documentId);
    DocumentData.Page byId = null;
    DocumentData.Page byNumber = null;
    if (pageId != null) {
      byId = pages.stream().filter(page -> page.id().equals(pageId)).findFirst().orElse(null);
      if (byId == null) {
        throw ApiException.validation("pageId does not belong to this document");
      }
    }
    if (pageNumber != null) {
      byNumber =
          pages.stream().filter(page -> page.pageNumber() == pageNumber).findFirst().orElse(null);
      if (byNumber == null) {
        throw ApiException.validation(
            "pageNumber " + pageNumber + " is not a page of this document");
      }
    }
    if (byId != null && byNumber != null && !byId.id().equals(byNumber.id())) {
      throw ApiException.validation("pageId and pageNumber refer to different pages");
    }
  }

  private <T> T inTransaction(UUID tenantId, UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId == null ? null : userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } catch (DataAccessException e) {
      throw translate(e);
    } finally {
      TenantContext.clear();
    }
  }

  /** Maps V24 guard/constraint failures onto accurate API errors; never a bare 500 for input. */
  static ApiException translate(DataAccessException failure) {
    PSQLException pg = findPostgresError(failure);
    if (pg != null) {
      ServerErrorMessage serverError = pg.getServerErrorMessage();
      if (serverError != null) {
        String constraint = serverError.getConstraint();
        if ("document_evidence_links_active_link_key".equals(constraint)) {
          return new ApiException(
              HttpStatus.CONFLICT,
              "EVIDENCE_ALREADY_LINKED",
              "evidence is already linked to this record");
        }
        String message = serverError.getMessage() == null ? "" : serverError.getMessage();
        if (message.contains("already linked")) {
          return new ApiException(HttpStatus.CONFLICT, "EVIDENCE_ALREADY_LINKED", message);
        }
        if (message.contains("not found in tenant")) {
          return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", message);
        }
        if (message.contains("actor context mismatch")
            || message.contains("not an active member")) {
          return ApiException.forbidden("FORBIDDEN", message);
        }
        if (message.contains("document is not Ready")
            || message.contains("different vendor")
            || message.contains("unknown evidence target type")) {
          return ApiException.validation(message);
        }
      }
    }
    return ApiException.validation("the request violates a data constraint");
  }

  private static @Nullable PSQLException findPostgresError(Throwable failure) {
    Throwable current = failure;
    while (current != null) {
      if (current instanceof PSQLException pg) {
        return pg;
      }
      current = current.getCause();
    }
    return null;
  }

  private static String messageOr(RuntimeException e, String fallback) {
    String message = e.getMessage();
    return message == null ? fallback : message;
  }

  private static ApiException storageNotConfigured(DocumentStorageUnavailableException e) {
    String message = e.getMessage();
    return new ApiException(
        HttpStatus.SERVICE_UNAVAILABLE,
        "DOCUMENT_STORAGE_NOT_CONFIGURED",
        message == null ? "document storage is not configured on this server" : message);
  }

  /**
   * Serializes the extracted pages for {@code replace_document_pages}. Keys are the snake_case
   * column names the function's {@code jsonb_to_recordset} expects, and the page hash is computed
   * here so the database needs no crypto extension.
   */
  private static String pagesJson(List<ExtractedPage> pages) {
    StringBuilder json = new StringBuilder("[");
    for (int i = 0; i < pages.size(); i++) {
      ExtractedPage page = pages.get(i);
      if (i > 0) {
        json.append(',');
      }
      json.append("{\"page_number\":")
          .append(page.pageNumber())
          .append(",\"text_content\":")
          .append(quoteJson(page.text()))
          .append(",\"text_sha256\":")
          .append(quoteJson(sha256Hex(page.text().getBytes(StandardCharsets.UTF_8))))
          .append('}');
    }
    return json.append(']').toString();
  }

  private static String sha256Hex(byte[] content) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  /** Minimal JSON string quoting; page text is user content and must never break the payload. */
  private static String quoteJson(String value) {
    StringBuilder out = new StringBuilder("\"");
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    return out.append('"').toString();
  }

  private static ApiException notFound(UUID documentId) {
    return new ApiException(
        HttpStatus.NOT_FOUND, "DOCUMENT_NOT_FOUND", "No document " + documentId);
  }
}
