package com.validexia.documents.infrastructure;

import com.validexia.documents.application.DocumentData.UploadCommand;
import com.validexia.documents.application.DocumentStoragePort;
import com.validexia.documents.application.DocumentStorageProperties;
import com.validexia.documents.application.DocumentStorageUnavailableException;
import com.validexia.documents.application.DocumentUploadException;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Local development filesystem adapter for document bytes (M3.12; one of two adapters behind {@link
 * DocumentStoragePort} since M3.41, selected by default). It makes no durability, availability,
 * backup, or malware-scanning claim, and it is disabled unless {@code
 * validexia.documents.storage-enabled=true} and an explicit {@code
 * validexia.documents.storage-base-path} outside the repository / any web-served directory are
 * configured. There is no default root and no silent fallback.
 *
 * <p>Bytes live under {@code <base>/<tenant_id>/<document_id>/<opaque_id>}: the client file name is
 * display metadata only and never becomes a path segment. Keys minted before M3.12 ({@code
 * <tenant>/<document>/<sanitized filename>}) remain readable through the same containment checks.
 * Tenant/document/file segments that are symlinks are refused, and every resolved real path must
 * stay under the real base directory.
 *
 * <p>Validation is enforced here, at the boundary where bytes meet the filesystem, before anything
 * is persisted: allowlisted types only (PDF, plain text, Markdown, CSV), checked by extension,
 * declared media type, and content signature (PDF magic; strict UTF-8 text with no NUL/control
 * bytes and no leading active-HTML markup). Writes go to a temp file in the document directory, are
 * verified by size and SHA-256, then atomically moved to the opaque key.
 */
public class DocumentStorageService implements DocumentStoragePort {

  public static final String MODE = "LOCAL_DEVELOPMENT";

  public static final String WARNING =
      "Local development storage: files are stored on this server's local disk only. "
          + "They are not durable, backed up, or replicated, and may be lost if the server or "
          + "its disk is replaced. Do not rely on this storage for records you must keep.";

  public static final List<String> SUPPORTED_MEDIA_TYPES =
      DocumentUploadValidator.SUPPORTED_MEDIA_TYPES;

  public static final List<String> SUPPORTED_EXTENSIONS =
      DocumentUploadValidator.SUPPORTED_EXTENSIONS;

  private final DocumentStorageProperties properties;

  public DocumentStorageService(DocumentStorageProperties properties) {
    this.properties = properties;
  }

  @Override
  public String mode() {
    return MODE;
  }

  @Override
  public String warning() {
    return WARNING;
  }

  @Override
  public boolean configured() {
    // Local adapter only: when object storage is selected this adapter is never the bean, and
    // a direct instance must not claim the S3 configuration as its own.
    return properties.storageEnabled()
        && !properties.objectStorageSelected()
        && properties.adapterKnown()
        && properties.storageBasePath() != null;
  }

  @Override
  public String validate(UploadCommand upload) {
    return DocumentUploadValidator.validate(properties, upload);
  }

  /** Display-name reduction shared by both adapters; never a storage path. */
  public static String displayFileName(String rawFileName) {
    return DocumentUploadValidator.displayFileName(rawFileName);
  }

  /** Throws the explicit unconfigured error upload/download must surface. */
  @Override
  public void requireConfigured() {
    if (!configured()) {
      throw new DocumentStorageUnavailableException(
          "document storage is not configured on this server; uploads and downloads are disabled");
    }
  }

  /**
   * Stores the upload under a fresh opaque key and returns the key. The key is server-internal:
   * callers persist it in metadata and never return it to clients.
   */
  @Override
  public String store(UUID tenantId, UUID documentId, UploadCommand upload) {
    requireConfigured();
    validate(upload);
    Path base = realBase(true);
    Path directory = documentDirectory(base, tenantId, documentId, true);
    String opaqueId = UUID.randomUUID().toString();
    Path target = directory.resolve(opaqueId);
    Path temp = directory.resolve(".tmp-" + UUID.randomUUID());
    try {
      Files.write(temp, upload.content(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      byte[] written = Files.readAllBytes(temp);
      if (written.length != upload.content().length
          || !DocumentUploadValidator.sha256Hex(written)
              .equals(DocumentUploadValidator.sha256Hex(upload.content()))) {
        throw new DocumentUploadException("the file could not be stored intact");
      }
      try {
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        // Same directory, so a plain move is still a rename, never a copy.
        Files.move(temp, target);
      }
    } catch (IOException | DocumentUploadException e) {
      cleanupTemp(temp, e);
      if (e instanceof DocumentUploadException uploadFailure) {
        throw uploadFailure;
      }
      throw new DocumentUploadException("the file could not be stored");
    }
    return tenantId + "/" + documentId + "/" + opaqueId;
  }

  /** Reads the stored bytes for an authorized, tenant-checked document. */
  @Override
  public byte[] read(UUID tenantId, UUID documentId, String storageKey) {
    requireConfigured();
    Path file = resolveKey(tenantId, documentId, storageKey);
    if (file == null || !Files.isRegularFile(file)) {
      throw new DocumentStorageUnavailableException(
          "the stored file is unavailable on this server");
    }
    try {
      return Files.readAllBytes(file);
    } catch (IOException e) {
      throw new DocumentStorageUnavailableException(
          "the stored file is unavailable on this server");
    }
  }

  /** True when the stored file is present and contained; false when unconfigured or missing. */
  @Override
  public boolean exists(UUID tenantId, UUID documentId, String storageKey) {
    if (!configured()) {
      return false;
    }
    Path file;
    try {
      file = resolveKey(tenantId, documentId, storageKey);
    } catch (DocumentStorageUnavailableException e) {
      return false;
    }
    return file != null && Files.isRegularFile(file);
  }

  /**
   * Removes stored bytes. Used ONLY for failed-upload cleanup — there is no user-facing document
   * deletion. Returns false when removal could not be completed (including unconfigured storage),
   * so the caller can surface a safe operational error instead of silently orphaning bytes.
   */
  @Override
  public boolean delete(UUID tenantId, UUID documentId, String storageKey) {
    if (!configured()) {
      return false;
    }
    Path file;
    try {
      file = resolveKeyForDelete(tenantId, documentId, storageKey);
    } catch (DocumentStorageUnavailableException e) {
      return false;
    }
    if (file == null) {
      return false;
    }
    try {
      Files.deleteIfExists(file);
      // Best effort: drop the now-empty document directory; a non-empty one is left alone.
      try {
        Files.deleteIfExists(file.getParent());
      } catch (IOException ignored) {
        // Directory not empty or already gone — the bytes are what matter.
      }
      return !Files.exists(file);
    } catch (IOException e) {
      return false;
    }
  }

  private void cleanupTemp(Path temp, Exception primary) {
    try {
      Files.deleteIfExists(temp);
    } catch (IOException cleanupFailure) {
      // Safe operational error: no paths, no keys, but the operator-visible fact that a temp
      // file may remain under the configured root.
      DocumentUploadException failure =
          new DocumentUploadException(
              "the file could not be stored and its temporary copy could not be cleaned up");
      failure.addSuppressed(primary);
      throw failure;
    }
  }

  private Path realBase(boolean create) {
    requireConfigured();
    Path base = Path.of(properties.storageBasePath()).toAbsolutePath().normalize();
    try {
      if (create) {
        Files.createDirectories(base);
      }
      if (!Files.isDirectory(base)) {
        throw new DocumentStorageUnavailableException(
            "document storage is not available on this server");
      }
      // The operator-configured root itself may legitimately be a symlink; containment is
      // judged against its real path. Segments below it may not be symlinks.
      return base.toRealPath();
    } catch (IOException e) {
      throw new DocumentStorageUnavailableException(
          "document storage is not available on this server");
    }
  }

  private Path documentDirectory(Path base, UUID tenantId, UUID documentId, boolean create) {
    Path tenantDir = base.resolve(tenantId.toString());
    Path documentDir = tenantDir.resolve(documentId.toString());
    try {
      if (create) {
        Files.createDirectories(documentDir);
      }
    } catch (IOException e) {
      throw new DocumentUploadException("the file could not be stored");
    }
    if (Files.isSymbolicLink(tenantDir) || Files.isSymbolicLink(documentDir)) {
      throw new DocumentStorageUnavailableException(
          "the stored file is unavailable on this server");
    }
    return documentDir;
  }

  /**
   * Resolves a storage key to a contained regular-file path, or null when the key is malformed,
   * belongs to another tenant/document, traverses a symlink, or escapes the base. Legacy
   * filename-segment keys resolve through exactly the same checks.
   */
  private @Nullable Path resolveKey(UUID tenantId, UUID documentId, String storageKey) {
    String segment = DocumentUploadValidator.keySegment(tenantId, documentId, storageKey);
    if (segment == null) {
      return null;
    }
    Path base;
    try {
      base = realBase(false);
    } catch (DocumentStorageUnavailableException e) {
      return null;
    }
    Path directory = documentDirectory(base, tenantId, documentId, false);
    Path file = directory.resolve(segment).normalize();
    if (!file.startsWith(base) || Files.isSymbolicLink(file)) {
      return null;
    }
    if (Files.exists(file)) {
      try {
        if (!file.toRealPath().startsWith(base)) {
          return null;
        }
      } catch (IOException e) {
        return null;
      }
    }
    return file;
  }

  /**
   * Delete resolution differs in one respect: a symlinked FILE may be unlinked (deleting a link
   * never touches its target), while symlinked directories are still refused.
   */
  private @Nullable Path resolveKeyForDelete(UUID tenantId, UUID documentId, String storageKey) {
    String segment = DocumentUploadValidator.keySegment(tenantId, documentId, storageKey);
    if (segment == null) {
      return null;
    }
    Path base;
    try {
      base = realBase(false);
    } catch (DocumentStorageUnavailableException e) {
      return null;
    }
    Path directory = documentDirectory(base, tenantId, documentId, false);
    Path file = directory.resolve(segment).normalize();
    return file.startsWith(base) ? file : null;
  }
}
