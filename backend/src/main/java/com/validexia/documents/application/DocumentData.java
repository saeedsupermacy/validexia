package com.validexia.documents.application;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Application-layer data for the documents slice (migrations V13 + V24). A document is a stored,
 * tenant-scoped file (PDF or plain text); PDF pages carry extracted text; evidence records are the
 * citations drawn from those pages; evidence links attach a document to a vendor, arrangement,
 * assessment, or fourth party without changing that record's state. Every field is data, never
 * instructions (D8).
 *
 * <p>This record is the INTERNAL shape: it carries the opaque {@code storageKey}, which must never
 * leave the server. The API returns {@link View} / {@link Detail} instead.
 */
public record DocumentData(
    UUID id,
    UUID tenantId,
    @Nullable UUID vendorId,
    String fileName,
    String fileType,
    long fileSize,
    String sha256,
    String storageKey,
    String processingStatus,
    int pageCount,
    @Nullable UUID uploadedByUserId,
    Instant createdAt,
    Instant updatedAt) {

  /** One extracted PDF page: its 1-based number and its text (blank pages extract to ""). */
  public record ExtractedPage(int pageNumber, String text) {}

  /** A persisted page row. */
  public record Page(UUID id, int pageNumber, String textContent, String textSha256) {}

  /** An evidence citation drawn from a document, optionally anchored to one page. */
  public record Evidence(
      UUID id,
      UUID documentId,
      @Nullable UUID pageId,
      @Nullable Integer pageNumber,
      String quoteText,
      String quoteSha256,
      Instant createdAt) {}

  /** A client upload, already freed of servlet types so the application layer stays web-free. */
  public record UploadCommand(
      String fileName, @Nullable String contentType, long size, byte[] content) {}

  /**
   * The API shape of a document: metadata and checksum, never the storage key or any path. {@code
   * storageMode} is always {@code LOCAL_DEVELOPMENT} in this slice — the only adapter that exists.
   */
  public record View(
      UUID id,
      UUID tenantId,
      @Nullable UUID vendorId,
      String fileName,
      String fileType,
      long fileSize,
      String sha256,
      String processingStatus,
      int pageCount,
      @Nullable UUID uploadedByUserId,
      String storageMode,
      Instant createdAt,
      Instant updatedAt) {

    static View of(DocumentData document, String storageMode) {
      return new View(
          document.id(),
          document.tenantId(),
          document.vendorId(),
          document.fileName(),
          document.fileType(),
          document.fileSize(),
          document.sha256(),
          document.processingStatus(),
          document.pageCount(),
          document.uploadedByUserId(),
          storageMode,
          document.createdAt(),
          document.updatedAt());
    }
  }

  /** One active evidence link from a document to a tenant record (V24). */
  public record Link(
      UUID id,
      UUID documentId,
      String targetType,
      UUID targetId,
      UUID linkedByUserId,
      Instant createdAt,
      @Nullable UUID unlinkedByUserId,
      @Nullable Instant unlinkedAt) {}

  /** Document detail: the {@link View} fields plus the active evidence-link summary. */
  public record Detail(
      UUID id,
      UUID tenantId,
      @Nullable UUID vendorId,
      String fileName,
      String fileType,
      long fileSize,
      String sha256,
      String processingStatus,
      int pageCount,
      @Nullable UUID uploadedByUserId,
      String storageMode,
      Instant createdAt,
      Instant updatedAt,
      List<Link> links) {

    static Detail of(DocumentData document, String storageMode, List<Link> links) {
      View view = View.of(document, storageMode);
      return new Detail(
          view.id(),
          view.tenantId(),
          view.vendorId(),
          view.fileName(),
          view.fileType(),
          view.fileSize(),
          view.sha256(),
          view.processingStatus(),
          view.pageCount(),
          view.uploadedByUserId(),
          view.storageMode(),
          view.createdAt(),
          view.updatedAt(),
          links);
    }
  }

  /** One bounded page of the document list. */
  public record PageResult(List<View> items, long total, int limit, int offset) {}

  /** List filters; every field optional, {@code limit}/{@code offset} already bounded. */
  public record ListQuery(
      @Nullable UUID vendorId,
      @Nullable String fileName,
      @Nullable String fileType,
      @Nullable UUID uploadedByUserId,
      @Nullable Instant createdFrom,
      @Nullable Instant createdTo,
      @Nullable String targetType,
      @Nullable UUID targetId,
      int limit,
      int offset) {}

  /**
   * Storage capability for the UI: configured or not, the mode, the durability warning, and the
   * enforced limits/types. Never carries a path.
   */
  public record StorageStatus(
      boolean configured,
      String mode,
      String warning,
      long maxFileSizeBytes,
      int maxPageCount,
      List<String> supportedMediaTypes,
      List<String> supportedExtensions) {}

  /** Authorized download bytes plus the metadata the controller needs for safe headers. */
  public record Download(String fileName, String fileType, byte[] content) {}
}
