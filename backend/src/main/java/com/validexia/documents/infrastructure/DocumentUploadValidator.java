package com.validexia.documents.infrastructure;

import com.validexia.documents.application.DocumentData.UploadCommand;
import com.validexia.documents.application.DocumentStoragePort;
import com.validexia.documents.application.DocumentStorageProperties;
import com.validexia.documents.application.DocumentUploadException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Shared upload validation and opaque-key rules for every storage adapter (extracted M3.41 so the
 * local and S3-compatible adapters enforce identical boundaries): allowlisted types only (PDF,
 * plain text, Markdown, CSV), checked by extension, declared media type, and content signature (PDF
 * magic; strict UTF-8 text with no NUL/control bytes and no leading active-HTML markup), before
 * anything is persisted anywhere.
 */
final class DocumentUploadValidator {

  static final List<String> SUPPORTED_MEDIA_TYPES = DocumentStoragePort.SUPPORTED_MEDIA_TYPES;

  static final List<String> SUPPORTED_EXTENSIONS = DocumentStoragePort.SUPPORTED_EXTENSIONS;

  /** The PDF header may be preceded by a little junk; scan the first kilobyte for it. */
  private static final int MAX_PDF_MAGIC_SCAN = 1024;

  private DocumentUploadValidator() {}

  /**
   * Validates an upload before anything is persisted and returns the server-determined media type
   * (never the client-asserted one). Rejects empty, oversize, unsupported, and signature-mismatched
   * content.
   */
  public static String validate(DocumentStorageProperties properties, UploadCommand upload) {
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

  /** Delegates to the port-level display-name rule shared by every adapter. */
  public static String displayFileName(String rawFileName) {
    return DocumentStoragePort.displayFileName(rawFileName);
  }

  static @Nullable String keySegment(UUID tenantId, UUID documentId, String storageKey) {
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

  static String sha256Hex(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }
}
