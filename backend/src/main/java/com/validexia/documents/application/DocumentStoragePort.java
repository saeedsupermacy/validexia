package com.validexia.documents.application;

import com.validexia.documents.application.DocumentData.UploadCommand;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Storage port for document bytes (M3.41). Exactly one adapter is selected by configuration: the
 * local development filesystem adapter (default, M3.12) or the S3-compatible object-storage adapter
 * (R2-targeted, env-gated, disabled by default). Selection never falls back silently: a
 * selected-but-unconfigured adapter reports unconfigured and every byte operation fails closed with
 * {@link DocumentStorageUnavailableException} (surfaced as an explicit 503).
 *
 * <p>Keys are opaque and tenant-scoped ({@code <tenant_id>/<document_id>/<opaque_id>}); they are
 * server-internal and never returned to clients. Downloads are always server-mediated — no adapter
 * exposes a public or signed URL.
 */
public interface DocumentStoragePort {

  List<String> SUPPORTED_MEDIA_TYPES =
      List.of("application/pdf", "text/plain", "text/markdown", "text/csv");

  List<String> SUPPORTED_EXTENSIONS = List.of(".pdf", ".txt", ".md", ".markdown", ".csv");

  int MAX_DISPLAY_NAME_LENGTH = 255;

  /** Adapter mode reported in API views/status, e.g. {@code LOCAL_DEVELOPMENT}. */
  String mode();

  /** Operator/user-facing durability warning for the selected adapter; never carries a path. */
  String warning();

  /** True only when the selected adapter is explicitly enabled AND fully configured. */
  boolean configured();

  /** Throws the explicit unconfigured error upload/download must surface. */
  void requireConfigured();

  /**
   * Validates an upload before anything is persisted and returns the server-determined media type.
   * Identical rules for every adapter.
   */
  String validate(UploadCommand upload);

  /** Stores the upload under a fresh opaque key and returns the key. */
  String store(UUID tenantId, UUID documentId, UploadCommand upload);

  /** Reads the stored bytes for an authorized, tenant-checked document. */
  byte[] read(UUID tenantId, UUID documentId, String storageKey);

  /** True when the stored object is present; false when unconfigured or missing. */
  boolean exists(UUID tenantId, UUID documentId, String storageKey);

  /**
   * Removes stored bytes (failed-upload cleanup only). Returns false when removal could not be
   * completed, including unconfigured storage.
   */
  boolean delete(UUID tenantId, UUID documentId, String storageKey);

  /**
   * Reduces a client-supplied name to safe display metadata: a single segment with separators,
   * parent references, and control characters removed, length-capped. The result is shown to users
   * and used for the download file name; it is never a storage path.
   */
  static String displayFileName(String rawFileName) {
    String name = rawFileName == null ? "" : rawFileName.trim().replace('\\', '/');
    int slash = name.lastIndexOf('/');
    if (slash >= 0) {
      name = name.substring(slash + 1);
    }
    name = name.replaceAll("[\\p{Cntrl}<>:\"|?*]", "_").trim();
    while (name.startsWith(".")) {
      name = name.substring(1);
    }
    if (name.length() > MAX_DISPLAY_NAME_LENGTH) {
      String extension = extensionOf(name);
      int keep = MAX_DISPLAY_NAME_LENGTH - extension.length();
      name = name.substring(0, Math.max(keep, 0)) + extension;
    }
    if (name.isEmpty()) {
      throw new DocumentUploadException("a file name is required");
    }
    return name;
  }

  private static String extensionOf(String fileName) {
    int dot = fileName.lastIndexOf('.');
    return dot < 0 ? "" : fileName.substring(dot).toLowerCase(Locale.ROOT);
  }
}
