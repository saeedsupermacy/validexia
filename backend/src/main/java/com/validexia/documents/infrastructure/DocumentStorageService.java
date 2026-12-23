package com.validexia.documents.infrastructure;

import com.validexia.documents.application.DocumentData.UploadCommand;
import com.validexia.documents.application.DocumentStorageProperties;
import com.validexia.documents.application.DocumentStorageUnavailableException;
import com.validexia.documents.application.DocumentUploadException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * Local development filesystem adapter for document bytes (M3.12). This is the ONLY storage
 * adapter: it makes no durability, availability, backup, or malware-scanning claim, and it is
 * disabled unless {@code validexia.documents.storage-enabled=true} and an explicit {@code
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
@Component
public class DocumentStorageService {

  public static final String MODE = "LOCAL_DEVELOPMENT";

  public static final String WARNING =
      "Local development storage: files are stored on this server's local disk only. "
          + "They are not durable, backed up, or replicated, and may be lost if the server or "
          + "its disk is replaced. Do not rely on this storage for records you must keep.";

  public static final List<String> SUPPORTED_MEDIA_TYPES =
      List.of("application/pdf", "text/plain", "text/markdown", "text/csv");

  public static final List<String> SUPPORTED_EXTENSIONS =
      List.of(".pdf", ".txt", ".md", ".markdown", ".csv");

  /** The PDF header may be preceded by a little junk; scan the first kilobyte for it. */
  private static final int MAX_PDF_MAGIC_SCAN = 1024;

  private static final int MAX_DISPLAY_NAME_LENGTH = 255;

  private final DocumentStorageProperties properties;

  public DocumentStorageService(DocumentStorageProperties properties) {
    this.properties = properties;
  }

  public boolean configured() {
    return properties.storageConfigured();
  }

  /** Throws the explicit unconfigured error upload/download must surface. */
  public void requireConfigured() {
    if (!configured()) {
      throw new DocumentStorageUnavailableException(
          "document storage is not configured on this server; uploads and downloads are disabled");
    }
  }

  /**
   * Validates an upload before anything is persisted and returns the server-determined media type
   * (never the client-asserted one). Rejects empty, oversize, unsupported, and signature-mismatched
   * content.
   */
  public String validate(UploadCommand upload) {
    if (upload.content() == null || upload.content().length == 0) {
      throw new DocumentUploadException("a non-empty file is required");
    }
    if (upload.content().length > properties.maxFileSizeBytes()) {
      throw new DocumentUploadException(
          "file exceeds the maximum size of " + properties.maxFileSizeBytes() + " bytes");
    }
    String displayName = displayFileName(upload.fileName());
    String extension = extensionOf(displayName);
    String mediaType =
        switch (extension) {
          case ".pdf" -> "application/pdf";
          case ".txt" -> "text/plain";
          case ".md", ".markdown" -> "text/markdown";
          case ".csv" -> "text/csv";
          default ->
              throw new DocumentUploadException(
                  "unsupported file type; accepted types are PDF, plain text (.txt), "
                      + "Markdown (.md), and CSV (.csv)");
        };
    requireDeclaredMediaMatches(upload.contentType(), extension, mediaType);
    if ("application/pdf".equals(mediaType)) {
      if (!hasPdfMagic(upload.content())) {
        throw new DocumentUploadException("file content is not a PDF");
      }
    } else {
      requirePlainText(upload.content());
    }
    return mediaType;
  }

  /**
   * Stores the upload under a fresh opaque key and returns the key. The key is server-internal:
   * callers persist it in metadata and never return it to clients.
   */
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
          || !sha256Hex(written).equals(sha256Hex(upload.content()))) {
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

  /**
   * Reduces a client-supplied name to safe display metadata: a single segment with separators,
   * parent references, and control characters removed, length-capped. The result is shown to users
   * and used for the download file name; it is never a storage path.
   */
  public static String displayFileName(String rawFileName) {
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
    String segment = keySegment(tenantId, documentId, storageKey);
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
    String segment = keySegment(tenantId, documentId, storageKey);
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

  private static @Nullable String keySegment(UUID tenantId, UUID documentId, String storageKey) {
    if (storageKey == null) {
      return null;
    }
    String[] segments = storageKey.split("/", -1);
    if (segments.length != 3
        || !segments[0].equals(tenantId.toString())
        || !segments[1].equals(documentId.toString())) {
      return null;
    }
    String segment = segments[2];
    if (segment.isEmpty()
        || segment.equals(".")
        || segment.equals("..")
        || segment.contains("\\")
        || segment.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
      return null;
    }
    return segment;
  }

  private static String extensionOf(String fileName) {
    int dot = fileName.lastIndexOf('.');
    return dot < 0 ? "" : fileName.substring(dot).toLowerCase(Locale.ROOT);
  }

  /**
   * The declared media type must agree with the extension when the client asserts a specific one.
   * Absent and generic binary types are accepted because the content signature decides.
   */
  private static void requireDeclaredMediaMatches(
      @Nullable String contentType, String extension, String mediaType) {
    if (contentType == null || contentType.isBlank()) {
      return;
    }
    String declared = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
    Set<String> generic = Set.of("application/octet-stream", "binary/octet-stream");
    if (generic.contains(declared) || declared.equals(mediaType)) {
      return;
    }
    // Common honest aliases browsers/OSes attach to text-family files.
    boolean alias =
        switch (extension) {
          case ".md", ".markdown" ->
              declared.equals("text/plain") || declared.equals("text/x-markdown");
          case ".csv" ->
              declared.equals("text/plain")
                  || declared.equals("application/vnd.ms-excel")
                  || declared.equals("text/x-csv");
          case ".txt" -> declared.startsWith("text/plain");
          default -> false;
        };
    if (!alias) {
      throw new DocumentUploadException("declared file type does not match the file extension");
    }
  }

  private static boolean hasPdfMagic(byte[] content) {
    int limit = Math.min(content.length, MAX_PDF_MAGIC_SCAN);
    for (int i = 0; i + 5 <= limit; i++) {
      if (content[i] == '%'
          && content[i + 1] == 'P'
          && content[i + 2] == 'D'
          && content[i + 3] == 'F'
          && content[i + 4] == '-') {
        return true;
      }
    }
    return false;
  }

  /**
   * Text-family signature check: strict UTF-8, no NUL or C0 controls beyond tab/newline/carriage
   * return/form feed, and no leading active-HTML markup (an HTML page renamed to .txt is not a text
   * document; downloads are attachment + nosniff regardless).
   */
  private static void requirePlainText(byte[] content) {
    String text;
    try {
      text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(content))
              .toString();
    } catch (CharacterCodingException e) {
      throw new DocumentUploadException("file content is not valid UTF-8 text");
    }
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == 0 || (c < 0x20 && c != '\t' && c != '\n' && c != '\r' && c != '\f') || c == 0x7f) {
        throw new DocumentUploadException("file content is not plain text");
      }
    }
    String head = text.stripLeading().toLowerCase(Locale.ROOT);
    if (head.startsWith("\ufeff")) {
      head = head.substring(1).stripLeading();
    }
    if (head.startsWith("<!doctype html")
        || head.startsWith("<html")
        || head.startsWith("<script")
        || head.startsWith("<?xml")) {
      throw new DocumentUploadException("file content is not plain text");
    }
  }

  private static String sha256Hex(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }
}
