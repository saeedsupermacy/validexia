package com.validexia.documents;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.documents.application.DocumentData.UploadCommand;
import com.validexia.documents.application.DocumentStorageProperties;
import com.validexia.documents.application.DocumentStorageUnavailableException;
import com.validexia.documents.application.DocumentUploadException;
import com.validexia.documents.infrastructure.DocumentStorageService;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The storage boundary (M3.12): explicit configuration with no silent default, opaque keys,
 * allowlisted types validated by extension + declared media + content signature, traversal and
 * symlink containment, temp-write/verify/atomic-move, and read/exists/delete for cleanup. Pure unit
 * tests against real temporary directories — never the repository.
 */
class DocumentStorageServiceTest {

  private final UUID tenantId = UUID.randomUUID();
  private final UUID documentId = UUID.randomUUID();

  private static byte[] pdf() {
    try (PDDocument document = new PDDocument()) {
      document.addPage(new PDPage());
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      document.save(out);
      return out.toByteArray();
    } catch (Exception e) {
      throw new IllegalStateException("could not build a test PDF", e);
    }
  }

  private DocumentStorageService service(Path base, long maxFileSizeBytes) {
    return new DocumentStorageService(
        DocumentStorageProperties.local(true, base.toString(), maxFileSizeBytes, 2_000));
  }

  private UploadCommand upload(String fileName, String contentType, byte[] content) {
    return new UploadCommand(fileName, contentType, content.length, content);
  }

  private UploadCommand pdfUpload(String fileName) {
    return upload(fileName, "application/pdf", pdf());
  }

  @Test
  void aValidPdfIsStoredUnderAnOpaqueKeyAndReadsBack(@TempDir Path base) {
    DocumentStorageService service = service(base, 20_000_000);
    byte[] content = pdf();
    String key = service.store(tenantId, documentId, upload("q.pdf", "application/pdf", content));
    // Opaque: tenant/document/<server id> — the client file name is never a path segment.
    assertTrue(key.startsWith(tenantId + "/" + documentId + "/"));
    assertFalse(key.contains("q.pdf"));
    assertTrue(Files.exists(base.resolve(key)));
    assertTrue(service.exists(tenantId, documentId, key));
    assertArrayEquals(content, service.read(tenantId, documentId, key));
  }

  @Test
  void duplicateDisplayNamesDoNotCollide(@TempDir Path base) {
    DocumentStorageService service = service(base, 20_000_000);
    UUID otherDocument = UUID.randomUUID();
    String first = service.store(tenantId, documentId, pdfUpload("same.pdf"));
    String second = service.store(tenantId, otherDocument, pdfUpload("same.pdf"));
    assertFalse(first.equals(second));
    assertTrue(service.exists(tenantId, documentId, first));
    assertTrue(service.exists(tenantId, otherDocument, second));
  }

  @Test
  void textMarkdownAndCsvAreAcceptedWithServerMediaTypes(@TempDir Path base) {
    DocumentStorageService service = service(base, 20_000_000);
    assertEquals(
        "text/plain",
        service.validate(
            upload("notes.txt", "text/plain", "hello\n".getBytes(StandardCharsets.UTF_8))));
    assertEquals(
        "text/markdown",
        service.validate(
            upload("readme.md", "text/markdown", "# Title\n".getBytes(StandardCharsets.UTF_8))));
    assertEquals(
        "text/csv",
        service.validate(
            upload("data.csv", "text/csv", "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8))));
    String key =
        service.store(
            tenantId,
            documentId,
            upload("notes.txt", "text/plain", "hello\n".getBytes(StandardCharsets.UTF_8)));
    assertEquals(
        "hello\n", new String(service.read(tenantId, documentId, key), StandardCharsets.UTF_8));
  }

  @Test
  void unconfiguredStorageRejectsStoreAndReadExplicitly(@TempDir Path base) {
    DocumentStorageService disabled =
        new DocumentStorageService(DocumentStorageProperties.local(false, base.toString(), 0, 0));
    DocumentStorageService noRoot =
        new DocumentStorageService(DocumentStorageProperties.local(true, null, 0, 0));
    DocumentStorageService blankRoot =
        new DocumentStorageService(DocumentStorageProperties.local(true, "  ", 0, 0));
    for (DocumentStorageService service :
        new DocumentStorageService[] {disabled, noRoot, blankRoot}) {
      assertFalse(service.configured());
      assertThrows(
          DocumentStorageUnavailableException.class,
          () -> service.store(tenantId, documentId, pdfUpload("q.pdf")));
      assertThrows(
          DocumentStorageUnavailableException.class,
          () -> service.read(tenantId, documentId, tenantId + "/" + documentId + "/x"));
      assertFalse(service.exists(tenantId, documentId, tenantId + "/" + documentId + "/x"));
      assertFalse(service.delete(tenantId, documentId, tenantId + "/" + documentId + "/x"));
    }
    // No silent fallback directory was created anywhere under the temp root.
    assertTrue(Files.notExists(base.resolve(tenantId.toString())));
  }

  @Test
  void contentThatIsNotAPdfIsRejected(@TempDir Path base) {
    assertThrows(
        DocumentUploadException.class,
        () ->
            service(base, 20_000_000)
                .store(
                    tenantId,
                    documentId,
                    upload("fake.pdf", "application/pdf", "nope".getBytes())));
  }

  @Test
  void unsupportedExtensionsAndDeclaredMediaMismatchAreRejected(@TempDir Path base) {
    DocumentStorageService service = service(base, 20_000_000);
    assertThrows(
        DocumentUploadException.class,
        () -> service.validate(upload("q.docx", "application/octet-stream", pdf())));
    assertThrows(
        DocumentUploadException.class,
        () -> service.validate(upload("q.html", "text/html", "<html></html>".getBytes())));
    assertThrows(
        DocumentUploadException.class,
        () -> service.validate(upload("q.pdf", "text/plain", pdf())));
    assertThrows(
        DocumentUploadException.class,
        () -> service.validate(upload("q.txt", "application/pdf", "hi".getBytes())));
  }

  @Test
  void binaryOrHtmlContentRenamedAsTextIsRejected(@TempDir Path base) {
    DocumentStorageService service = service(base, 20_000_000);
    assertThrows(
        DocumentUploadException.class,
        () -> service.validate(upload("q.txt", "text/plain", pdf())));
    assertThrows(
        DocumentUploadException.class,
        () ->
            service.validate(
                upload("q.txt", "text/plain", "<html><script>alert(1)</script>".getBytes())));
    assertThrows(
        DocumentUploadException.class,
        () -> service.validate(upload("q.csv", "text/csv", new byte[] {0x61, 0x00, 0x62})));
    assertThrows(
        DocumentUploadException.class,
        () ->
            service.validate(
                upload("q.md", "text/markdown", new byte[] {(byte) 0xff, (byte) 0xfe, 0x61})));
  }

  @Test
  void aFileAboveTheByteCeilingIsRejectedBeforeItIsWritten(@TempDir Path base) {
    byte[] content = pdf();
    assertThrows(
        DocumentUploadException.class,
        () ->
            service(base, content.length - 1)
                .store(tenantId, documentId, upload("big.pdf", "application/pdf", content)));
    assertTrue(Files.notExists(base.resolve(tenantId.toString())));
  }

  @Test
  void anEmptyUploadIsRejected(@TempDir Path base) {
    assertThrows(
        DocumentUploadException.class,
        () ->
            service(base, 20_000_000)
                .store(tenantId, documentId, upload("empty.pdf", "application/pdf", new byte[0])));
  }

  @Test
  void maliciousFileNamesNeverBecomePaths(@TempDir Path base) {
    DocumentStorageService service = service(base, 20_000_000);
    String key = service.store(tenantId, documentId, pdfUpload("../../etc/passwd\u0000.pdf"));
    assertFalse(key.contains("passwd"));
    assertTrue(base.resolve(key).normalize().startsWith(base.normalize()));
    assertEquals(
        "passwd_.pdf", DocumentStorageService.displayFileName("../../etc/passwd\u0000.pdf"));
    assertEquals("report.pdf", DocumentStorageService.displayFileName("C:\\Users\\x\\report.pdf"));
  }

  @Test
  void aBlankFileNameIsRejected(@TempDir Path base) {
    assertThrows(
        DocumentUploadException.class,
        () -> service(base, 20_000_000).store(tenantId, documentId, pdfUpload("   ")));
  }

  @Test
  void legacyFilenameKeysRemainReadableAndDeletable(@TempDir Path base) throws Exception {
    // Pre-M3.12 layout: <base>/<tenant>/<document>/<sanitized filename>.
    Path legacy =
        base.resolve(tenantId.toString()).resolve(documentId.toString()).resolve("old report.pdf");
    Files.createDirectories(legacy.getParent());
    byte[] content = pdf();
    Files.write(legacy, content);
    DocumentStorageService service = service(base, 20_000_000);
    String legacyKey = tenantId + "/" + documentId + "/old report.pdf";
    assertTrue(service.exists(tenantId, documentId, legacyKey));
    assertArrayEquals(content, service.read(tenantId, documentId, legacyKey));
    assertTrue(service.delete(tenantId, documentId, legacyKey));
    assertFalse(service.exists(tenantId, documentId, legacyKey));
  }

  @Test
  void keysForAnotherTenantOrDocumentAreRefused(@TempDir Path base) {
    DocumentStorageService service = service(base, 20_000_000);
    String key = service.store(tenantId, documentId, pdfUpload("q.pdf"));
    UUID otherTenant = UUID.randomUUID();
    assertFalse(service.exists(otherTenant, documentId, key));
    assertThrows(
        DocumentStorageUnavailableException.class,
        () -> service.read(otherTenant, documentId, key));
    assertFalse(service.delete(otherTenant, documentId, key));
    assertTrue(service.exists(tenantId, documentId, key));
    // Traversal-shaped keys never resolve.
    assertFalse(service.exists(tenantId, documentId, tenantId + "/" + documentId + "/.."));
    assertFalse(service.exists(tenantId, documentId, tenantId + "/" + documentId + "/a/b"));
  }

  @Test
  void symlinkedSegmentsAreRefused(@TempDir Path base) throws Exception {
    Path outside = Files.createDirectories(base.resolve("outside"));
    Files.write(outside.resolve("secret.pdf"), pdf());
    DocumentStorageService service = service(base, 20_000_000);
    String key = service.store(tenantId, documentId, pdfUpload("q.pdf"));
    Path stored = base.resolve(key);
    Files.delete(stored);
    Files.createSymbolicLink(stored, outside.resolve("secret.pdf"));
    assertFalse(service.exists(tenantId, documentId, key));
    assertThrows(
        DocumentStorageUnavailableException.class, () -> service.read(tenantId, documentId, key));
    // Deleting removes the link itself, never the target.
    assertTrue(service.delete(tenantId, documentId, key));
    assertTrue(Files.exists(outside.resolve("secret.pdf")));
  }

  @Test
  void missingFileIsUnavailableNotEmpty(@TempDir Path base) {
    DocumentStorageService service = service(base, 20_000_000);
    String key = tenantId + "/" + documentId + "/" + UUID.randomUUID();
    assertFalse(service.exists(tenantId, documentId, key));
    DocumentStorageUnavailableException failure =
        assertThrows(
            DocumentStorageUnavailableException.class,
            () -> service.read(tenantId, documentId, key));
    assertFalse(failure.getMessage().contains(base.toString()));
  }

  @Test
  void deleteRemovesBytesForCleanup(@TempDir Path base) {
    DocumentStorageService service = service(base, 20_000_000);
    String key = service.store(tenantId, documentId, pdfUpload("q.pdf"));
    assertTrue(service.delete(tenantId, documentId, key));
    assertFalse(Files.exists(base.resolve(key)));
    // Idempotent: deleting again still reports success (nothing remains).
    assertTrue(service.delete(tenantId, documentId, key));
  }
}
