package com.validexia.documents;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * End-to-end document flows through the real filter chain: upload a PDF, extract its pages, record
 * an evidence citation, and confirm a second tenant sees none of it.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test",
      "validexia.documents.storage-enabled=true",
      "validexia.documents.storage-base-path=${java.io.tmpdir}/validexia-test-documents"
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class DocumentsFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  private static final JsonMapper json = JsonMapper.builder().build();

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(), Instant.now(), 60, Map.of("sub", subject, "sid", "s-" + subject));
  }

  private UUID tenantWithMember(String subject) throws Exception {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Document Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    String token = token(subject);
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk());
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, 'admin')",
        userId,
        tenantId);
    return tenantId;
  }

  /** Builds a real, valid PDF with one text-bearing page per requested page. */
  private static byte[] pdfWithPages(int pageCount) {
    try (PDDocument document = new PDDocument()) {
      for (int i = 0; i < pageCount; i++) {
        PDPage page = new PDPage();
        document.addPage(page);
        try (PDPageContentStream content = new PDPageContentStream(document, page)) {
          content.beginText();
          // PDFBox 3 removed the PDType1Font.HELVETICA_BOLD constants; standard 14 fonts are
          // constructed from Standard14Fonts.FontName.
          content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD), 12);
          content.newLineAtOffset(72, 700);
          content.showText("Validexia test page " + (i + 1));
          content.endText();
        }
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      document.save(out);
      return out.toByteArray();
    } catch (Exception e) {
      throw new IllegalStateException("could not build a test PDF", e);
    }
  }

  private String upload(String token, UUID tenantId, byte[] pdf, String fileName) throws Exception {
    return mvc.perform(
            multipart("/api/v1/documents")
                .file(new MockMultipartFile("file", fileName, "application/pdf", pdf))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.processingStatus").value("Ready"))
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @Test
  void uploadExtractsPagesAndRecordsEvidence() throws Exception {
    String subject = "doc-flow-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);

    String body = upload(token, tenantId, pdfWithPages(3), "questionnaire.pdf");
    String documentId = json.readTree(body).get("id").asText();

    // Page boundaries survived extraction: one row per page, in order, with hashes.
    mvc.perform(
            get("/api/v1/documents/" + documentId + "/pages")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(3))
        .andExpect(jsonPath("$[0].pageNumber").value(1))
        .andExpect(jsonPath("$[2].pageNumber").value(3))
        .andExpect(
            jsonPath("$[0].textContent").value(org.hamcrest.Matchers.containsString("test page 1")))
        .andExpect(jsonPath("$[0].textSha256").isNotEmpty());

    // An evidence citation is anchored to a page.
    mvc.perform(
            post("/api/v1/documents/" + documentId + "/evidence")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType("application/json")
                .content("{\"pageNumber\":1,\"quoteText\":\"Validexia test page 1\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.pageNumber").value(1))
        .andExpect(jsonPath("$.quoteSha256").isNotEmpty());

    mvc.perform(
            get("/api/v1/documents/" + documentId + "/evidence")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1));
  }

  @Test
  void tenantsCannotSeeEachOthersDocuments() throws Exception {
    String subjectA = "doc-a-" + UUID.randomUUID();
    String tokenA = token(subjectA);
    UUID tenantA = tenantWithMember(subjectA);
    String body = upload(tokenA, tenantA, pdfWithPages(1), "a.pdf");
    String documentId = json.readTree(body).get("id").asText();

    String subjectB = "doc-b-" + UUID.randomUUID();
    String tokenB = token(subjectB);
    UUID tenantB = tenantWithMember(subjectB);

    mvc.perform(
            get("/api/v1/documents")
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(0))
        .andExpect(jsonPath("$.items.length()").value(0));

    mvc.perform(
            get("/api/v1/documents/" + documentId)
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isNotFound());

    mvc.perform(
            get("/api/v1/documents/" + documentId + "/pages")
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isNotFound());
  }

  @Test
  void nonPdfContentIsRejectedEvenWithAPdfFileName() throws Exception {
    String subject = "doc-notpdf-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);

    mvc.perform(
            multipart("/api/v1/documents")
                .file(
                    new MockMultipartFile(
                        "file", "fake.pdf", "application/pdf", "this is not a PDF".getBytes()))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isBadRequest());
  }

  @Test
  void theTenantHeaderIsRequired() throws Exception {
    String subject = "doc-noheader-" + UUID.randomUUID();
    String token = token(subject);

    mvc.perform(
            multipart("/api/v1/documents")
                .file(new MockMultipartFile("file", "q.pdf", "application/pdf", pdfWithPages(1)))
                .header("Authorization", "Bearer " + token))
        .andExpect(status().isBadRequest());
  }

  // ---- M2: evidence page-reference validation ----------------------------------------

  /** Posts one evidence citation and returns the HTTP status, for assertion. */
  private int evidenceStatus(String token, UUID tenantId, String documentId, String body)
      throws Exception {
    return mvc.perform(
            post("/api/v1/documents/" + documentId + "/evidence")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType("application/json")
                .content(body))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private JsonNode pagesOf(String token, UUID tenantId, String documentId) throws Exception {
    String body =
        mvc.perform(
                get("/api/v1/documents/" + documentId + "/pages")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body);
  }

  private String documentId(String token, UUID tenantId, int pages, String fileName)
      throws Exception {
    return json.readTree(upload(token, tenantId, pdfWithPages(pages), fileName)).get("id").asText();
  }

  @Test
  void evidenceAcceptsValidAndUnanchoredPageReferences() throws Exception {
    String subject = "doc-ev-ok-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    String documentId = documentId(token, tenantId, 3, "ev.pdf");
    JsonNode pages = pagesOf(token, tenantId, documentId);
    String page1 = pages.get(0).get("id").asText();
    String page2 = pages.get(1).get("id").asText();

    org.junit.jupiter.api.Assertions.assertEquals(
        200,
        evidenceStatus(
            token, tenantId, documentId, "{\"pageNumber\":2,\"quoteText\":\"by number\"}"));
    org.junit.jupiter.api.Assertions.assertEquals(
        200,
        evidenceStatus(
            token, tenantId, documentId, "{\"pageId\":\"" + page1 + "\",\"quoteText\":\"by id\"}"));
    org.junit.jupiter.api.Assertions.assertEquals(
        200,
        evidenceStatus(
            token,
            tenantId,
            documentId,
            "{\"pageId\":\"" + page2 + "\",\"pageNumber\":2,\"quoteText\":\"both agree\"}"));
    // Unanchored evidence stays legal.
    org.junit.jupiter.api.Assertions.assertEquals(
        200, evidenceStatus(token, tenantId, documentId, "{\"quoteText\":\"unanchored\"}"));
  }

  @Test
  void evidenceRejectsFabricatedPageReferences() throws Exception {
    String subject = "doc-ev-bad-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    String documentId = documentId(token, tenantId, 2, "ev.pdf");
    String page1 = pagesOf(token, tenantId, documentId).get(0).get("id").asText();

    // Out-of-range and non-positive page numbers.
    org.junit.jupiter.api.Assertions.assertEquals(
        400,
        evidenceStatus(token, tenantId, documentId, "{\"pageNumber\":999,\"quoteText\":\"x\"}"));
    org.junit.jupiter.api.Assertions.assertEquals(
        400, evidenceStatus(token, tenantId, documentId, "{\"pageNumber\":0,\"quoteText\":\"x\"}"));
    org.junit.jupiter.api.Assertions.assertEquals(
        400,
        evidenceStatus(token, tenantId, documentId, "{\"pageNumber\":-1,\"quoteText\":\"x\"}"));
    // Unknown page id.
    org.junit.jupiter.api.Assertions.assertEquals(
        400,
        evidenceStatus(
            token,
            tenantId,
            documentId,
            "{\"pageId\":\"" + UUID.randomUUID() + "\",\"quoteText\":\"x\"}"));
    // Id and number name different pages.
    org.junit.jupiter.api.Assertions.assertEquals(
        400,
        evidenceStatus(
            token,
            tenantId,
            documentId,
            "{\"pageId\":\"" + page1 + "\",\"pageNumber\":2,\"quoteText\":\"x\"}"));
  }

  @Test
  void evidenceCannotReferenceAnotherDocumentsPage() throws Exception {
    String subject = "doc-ev-xdoc-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    String docA = documentId(token, tenantId, 2, "a.pdf");
    String docB = documentId(token, tenantId, 1, "b.pdf");
    String pageA = pagesOf(token, tenantId, docA).get(0).get("id").asText();

    // A page id owned by document A.
    org.junit.jupiter.api.Assertions.assertEquals(
        400,
        evidenceStatus(
            token, tenantId, docB, "{\"pageId\":\"" + pageA + "\",\"quoteText\":\"x\"}"));
    // Page 2 exists in A but not in the single-page B.
    org.junit.jupiter.api.Assertions.assertEquals(
        400, evidenceStatus(token, tenantId, docB, "{\"pageNumber\":2,\"quoteText\":\"x\"}"));
  }

  @Test
  void crossTenantEvidenceCreationIsRejected() throws Exception {
    String subjectA = "doc-ev-a-" + UUID.randomUUID();
    String tokenA = token(subjectA);
    UUID tenantA = tenantWithMember(subjectA);
    String documentId = documentId(tokenA, tenantA, 1, "a.pdf");

    String subjectB = "doc-ev-b-" + UUID.randomUUID();
    String tokenB = token(subjectB);
    UUID tenantB = tenantWithMember(subjectB);

    // Tenant B cannot cite tenant A's document, anchored or not.
    org.junit.jupiter.api.Assertions.assertEquals(
        404, evidenceStatus(tokenB, tenantB, documentId, "{\"pageNumber\":1,\"quoteText\":\"x\"}"));
    org.junit.jupiter.api.Assertions.assertEquals(
        404, evidenceStatus(tokenB, tenantB, documentId, "{\"quoteText\":\"x\"}"));
  }

  // ---- Finding 1: evidence requires a Ready document ----------------------------------

  /**
   * Uploads bytes that pass storage validation (a {@code .pdf} name and the {@code %PDF-} magic
   * header) but cannot be parsed, so the service persists the document as {@code Failed} and
   * returns 422. Returns the failed document's id, read back from the tenant's document list.
   */
  private String failedDocumentId(String token, UUID tenantId, byte[] pdf, String fileName)
      throws Exception {
    mvc.perform(
            multipart("/api/v1/documents")
                .file(new MockMultipartFile("file", fileName, "application/pdf", pdf))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("DOCUMENT_EXTRACTION_FAILED"));
    String list =
        mvc.perform(
                get("/api/v1/documents")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(1))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(list).get("items").get(0).get("id").asText();
  }

  /** A payload that passes storage validation but is not a parseable PDF. */
  private static byte[] unparseablePdf() {
    return "%PDF-1.7".getBytes();
  }

  @Test
  void aFailedPdfIsPersistedAndRejectedByTheApi() throws Exception {
    String subject = "doc-failed-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);

    String documentId = failedDocumentId(token, tenantId, unparseablePdf(), "broken.pdf");

    // The failure is retained as an audit artifact: the row exists, is Failed, and has no pages.
    mvc.perform(
            get("/api/v1/documents/" + documentId)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.processingStatus").value("Failed"))
        .andExpect(jsonPath("$.pageCount").value(0));

    mvc.perform(
            get("/api/v1/documents/" + documentId + "/pages")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(0))
        .andExpect(jsonPath("$.items.length()").value(0));
  }

  @Test
  void evidenceAgainstAFailedDocumentIsRejected() throws Exception {
    String subject = "doc-failed-ev-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    String documentId = failedDocumentId(token, tenantId, unparseablePdf(), "broken.pdf");

    // Unanchored evidence is the case that previously succeeded.
    org.junit.jupiter.api.Assertions.assertEquals(
        400, evidenceStatus(token, tenantId, documentId, "{\"quoteText\":\"unanchored\"}"));
    // Anchored evidence was already rejected because a failed document has no pages.
    org.junit.jupiter.api.Assertions.assertEquals(
        400, evidenceStatus(token, tenantId, documentId, "{\"pageNumber\":1,\"quoteText\":\"x\"}"));

    // Neither attempt stored anything.
    mvc.perform(
            get("/api/v1/documents/" + documentId + "/evidence")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(0))
        .andExpect(jsonPath("$.items.length()").value(0));
  }

  @Test
  void crossTenantAccessToAFailedDocumentIsStillNotFound() throws Exception {
    String subjectA = "doc-failed-a-" + UUID.randomUUID();
    String tokenA = token(subjectA);
    UUID tenantA = tenantWithMember(subjectA);
    String documentId = failedDocumentId(tokenA, tenantA, unparseablePdf(), "broken.pdf");

    String subjectB = "doc-failed-b-" + UUID.randomUUID();
    String tokenB = token(subjectB);
    UUID tenantB = tenantWithMember(subjectB);

    // The tenant check runs before the status check, so a foreign Failed document is still a 404.
    org.junit.jupiter.api.Assertions.assertEquals(
        404, evidenceStatus(tokenB, tenantB, documentId, "{\"quoteText\":\"x\"}"));
    org.junit.jupiter.api.Assertions.assertEquals(
        404, evidenceStatus(tokenB, tenantB, documentId, "{\"pageNumber\":1,\"quoteText\":\"x\"}"));
    mvc.perform(
            get("/api/v1/documents/" + documentId)
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isNotFound());
  }

  @Test
  void evidenceAgainstAReadyDocumentStillSucceeds() throws Exception {
    String subject = "doc-ready-ev-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    String documentId = documentId(token, tenantId, 1, "ready.pdf");

    org.junit.jupiter.api.Assertions.assertEquals(
        200, evidenceStatus(token, tenantId, documentId, "{\"quoteText\":\"unanchored\"}"));
    org.junit.jupiter.api.Assertions.assertEquals(
        200,
        evidenceStatus(
            token, tenantId, documentId, "{\"pageNumber\":1,\"quoteText\":\"anchored\"}"));
  }

  // ---- M3.12: storage, types, download, evidence links ----------------------------

  private static final java.nio.file.Path STORAGE_ROOT =
      java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "validexia-test-documents");

  private UUID userId(String subject) {
    return directory.findUser(subject).orElseThrow().userId();
  }

  private UUID seedVendor(UUID tenantId) {
    UUID vendorId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.vendors (id, tenant_id, name, code) VALUES (?, ?, 'Vendor', ?)",
        vendorId,
        tenantId,
        "V-" + vendorId);
    return vendorId;
  }

  private String uploadText(
      String token, UUID tenantId, String fileName, String contentType, byte[] content)
      throws Exception {
    return mvc.perform(
            multipart("/api/v1/documents")
                .file(new MockMultipartFile("file", fileName, contentType, content))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.processingStatus").value("Ready"))
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  private int linkStatus(String token, UUID tenantId, String documentId, String body)
      throws Exception {
    return mvc.perform(
            post("/api/v1/documents/" + documentId + "/evidence-links")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId)
                .contentType("application/json")
                .content(body))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private String linkBody(String targetType, UUID targetId) {
    return "{\"targetType\":\"" + targetType + "\",\"targetId\":\"" + targetId + "\"}";
  }

  @Test
  void textUploadIsReadyWithNoPagesChecksumAndSafeDownload() throws Exception {
    String subject = "doc-text-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    byte[] content =
        "evidence notes\nsecond line\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    String body = uploadText(token, tenantId, "notes.txt", "text/plain", content);
    JsonNode document = json.readTree(body);
    String documentId = document.get("id").asText();
    org.junit.jupiter.api.Assertions.assertEquals("text/plain", document.get("fileType").asText());
    org.junit.jupiter.api.Assertions.assertEquals(0, document.get("pageCount").asInt());
    org.junit.jupiter.api.Assertions.assertEquals(
        "LOCAL_DEVELOPMENT", document.get("storageMode").asText());
    // The storage key and any filesystem path never leave the server.
    org.junit.jupiter.api.Assertions.assertFalse(body.contains("storageKey"));
    org.junit.jupiter.api.Assertions.assertFalse(body.contains(STORAGE_ROOT.toString()));
    String expectedSha =
        java.util.HexFormat.of()
            .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
    org.junit.jupiter.api.Assertions.assertEquals(expectedSha, document.get("sha256").asText());

    var download =
        mvc.perform(
                get("/api/v1/documents/" + documentId + "/download")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse();
    org.junit.jupiter.api.Assertions.assertArrayEquals(content, download.getContentAsByteArray());
    String disposition = download.getHeader("Content-Disposition");
    org.junit.jupiter.api.Assertions.assertTrue(
        disposition != null && disposition.startsWith("attachment;"), disposition);
    org.junit.jupiter.api.Assertions.assertTrue(disposition.contains("notes.txt"), disposition);
    org.junit.jupiter.api.Assertions.assertEquals(
        "nosniff", download.getHeader("X-Content-Type-Options"));
    org.junit.jupiter.api.Assertions.assertTrue(
        download.getContentType() != null && download.getContentType().startsWith("text/plain"),
        download.getContentType());
  }

  @Test
  void unsupportedSignatureMismatchAndEmptyUploadsAreRejected() throws Exception {
    String subject = "doc-reject-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);

    String[][] rejected = {
      {"page.html", "text/html", "<html><script>alert(1)</script></html>"},
      {"fake.txt", "text/plain", "<html>not text</html>"},
      {"data.docx", "application/octet-stream", "whatever"},
    };
    for (String[] file : rejected) {
      mvc.perform(
              multipart("/api/v1/documents")
                  .file(new MockMultipartFile("file", file[0], file[1], file[2].getBytes()))
                  .header("Authorization", "Bearer " + token)
                  .header("X-Tenant-Id", tenantId))
          .andExpect(status().isBadRequest());
    }
    // PDF bytes renamed to .txt: signature mismatch.
    mvc.perform(
            multipart("/api/v1/documents")
                .file(new MockMultipartFile("file", "renamed.txt", "text/plain", pdfWithPages(1)))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isBadRequest());
    // Empty file.
    mvc.perform(
            multipart("/api/v1/documents")
                .file(new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0]))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isBadRequest());
    // Nothing was persisted for any rejected upload.
    mvc.perform(
            get("/api/v1/documents")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(0));
  }

  @Test
  void oversizeUploadIsRejected() throws Exception {
    String subject = "doc-big-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    byte[] content = new byte[20 * 1024 * 1024 + 1];
    java.util.Arrays.fill(content, (byte) 'a');
    mvc.perform(
            multipart("/api/v1/documents")
                .file(new MockMultipartFile("file", "big.txt", "text/plain", content))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isBadRequest());
  }

  @Test
  void duplicateNamesCoexistAndListIsBoundedAndFiltered() throws Exception {
    String subject = "doc-list-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    uploadText(token, tenantId, "same.txt", "text/plain", "one".getBytes());
    uploadText(token, tenantId, "same.txt", "text/plain", "two".getBytes());
    upload(token, tenantId, pdfWithPages(1), "report.pdf");

    mvc.perform(
            get("/api/v1/documents")
                .param("limit", "2")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(3))
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.limit").value(2));
    mvc.perform(
            get("/api/v1/documents")
                .param("fileName", "same")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(2));
    mvc.perform(
            get("/api/v1/documents")
                .param("fileType", "application/pdf")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.items[0].fileName").value("report.pdf"));
    // Limit is clamped to the bound even when the caller asks for more.
    mvc.perform(
            get("/api/v1/documents")
                .param("limit", "10000")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.limit").value(100));
  }

  @Test
  void downloadIsTenantScopedAndMissingOrAlteredFileIsUnavailable() throws Exception {
    String subjectA = "doc-dl-a-" + UUID.randomUUID();
    String tokenA = token(subjectA);
    UUID tenantA = tenantWithMember(subjectA);
    String body = uploadText(tokenA, tenantA, "a.txt", "text/plain", "secret".getBytes());
    String documentId = json.readTree(body).get("id").asText();

    String subjectB = "doc-dl-b-" + UUID.randomUUID();
    String tokenB = token(subjectB);
    UUID tenantB = tenantWithMember(subjectB);
    mvc.perform(
            get("/api/v1/documents/" + documentId + "/download")
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isNotFound());

    // Remove the stored bytes behind the metadata's back: explicit unavailable, no path leaked.
    String storageKey =
        admin.queryForObject(
            "SELECT storage_key FROM public.documents WHERE id = ?",
            String.class,
            UUID.fromString(documentId));
    java.nio.file.Path stored = STORAGE_ROOT.resolve(storageKey);
    byte[] original = java.nio.file.Files.readAllBytes(stored);
    java.nio.file.Files.delete(stored);
    var missing =
        mvc.perform(
                get("/api/v1/documents/" + documentId + "/download")
                    .header("Authorization", "Bearer " + tokenA)
                    .header("X-Tenant-Id", tenantA))
            .andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.code").value("DOCUMENT_FILE_UNAVAILABLE"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    org.junit.jupiter.api.Assertions.assertFalse(missing.contains(STORAGE_ROOT.toString()));

    // Same length, different bytes: the checksum check refuses the download.
    byte[] altered = original.clone();
    altered[0] = (byte) (altered[0] == 'x' ? 'y' : 'x');
    java.nio.file.Files.write(stored, altered);
    mvc.perform(
            get("/api/v1/documents/" + documentId + "/download")
                .header("Authorization", "Bearer " + tokenA)
                .header("X-Tenant-Id", tenantA))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("DOCUMENT_FILE_UNAVAILABLE"));
  }

  @Test
  void storageStatusReportsLocalDevelopmentWithoutAPath() throws Exception {
    String subject = "doc-status-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    String body =
        mvc.perform(
                get("/api/v1/documents/storage-status")
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.configured").value(true))
            .andExpect(jsonPath("$.mode").value("LOCAL_DEVELOPMENT"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    org.junit.jupiter.api.Assertions.assertTrue(body.contains("Local development storage"), body);
    org.junit.jupiter.api.Assertions.assertFalse(body.contains(STORAGE_ROOT.toString()), body);
  }

  @Test
  void metadataFailureCleansUpStoredBytes() throws Exception {
    String subject = "doc-cleanup-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    // A vendorId outside the tenant fails metadata registration after bytes are stored.
    mvc.perform(
            multipart("/api/v1/documents")
                .file(new MockMultipartFile("file", "q.txt", "text/plain", "hi".getBytes()))
                .param("vendorId", UUID.randomUUID().toString())
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isBadRequest());
    java.nio.file.Path tenantDir = STORAGE_ROOT.resolve(tenantId.toString());
    long remaining = 0;
    if (java.nio.file.Files.exists(tenantDir)) {
      try (var paths = java.nio.file.Files.walk(tenantDir)) {
        remaining = paths.filter(java.nio.file.Files::isRegularFile).count();
      }
    }
    org.junit.jupiter.api.Assertions.assertEquals(0, remaining, "orphaned bytes after cleanup");
  }

  @Test
  void evidenceLinksCoverAllFourTargetsWithoutChangingTheirState() throws Exception {
    String subject = "doc-links-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = tenantWithMember(subject);
    UUID vendorId = seedVendor(tenantId);
    UUID arrangementId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.third_party_arrangements (id, tenant_id, vendor_id, service_name,"
            + " materiality) VALUES (?, ?, ?, 'Hosting', 'Material')",
        arrangementId,
        tenantId,
        vendorId);
    UUID assessmentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.assessments (id, tenant_id, vendor_id, created_by_user_id)"
            + " VALUES (?, ?, ?, ?)",
        assessmentId,
        tenantId,
        vendorId,
        userId(subject));
    UUID fourthPartyId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.fourth_parties (id, tenant_id, name, party_type, created_by_user_id)"
            + " VALUES (?, ?, 'Sub Co', 'SUBPROCESSOR', ?)",
        fourthPartyId,
        tenantId,
        userId(subject));

    String documentId =
        json.readTree(uploadText(token, tenantId, "evidence.txt", "text/plain", "proof".getBytes()))
            .get("id")
            .asText();

    org.junit.jupiter.api.Assertions.assertEquals(
        200, linkStatus(token, tenantId, documentId, linkBody("VENDOR", vendorId)));
    org.junit.jupiter.api.Assertions.assertEquals(
        200, linkStatus(token, tenantId, documentId, linkBody("ARRANGEMENT", arrangementId)));
    org.junit.jupiter.api.Assertions.assertEquals(
        200, linkStatus(token, tenantId, documentId, linkBody("ASSESSMENT", assessmentId)));
    org.junit.jupiter.api.Assertions.assertEquals(
        200, linkStatus(token, tenantId, documentId, linkBody("FOURTH_PARTY", fourthPartyId)));
    // Duplicate active link conflicts; unknown target 404s; unknown type 400s.
    org.junit.jupiter.api.Assertions.assertEquals(
        409, linkStatus(token, tenantId, documentId, linkBody("VENDOR", vendorId)));
    org.junit.jupiter.api.Assertions.assertEquals(
        404, linkStatus(token, tenantId, documentId, linkBody("VENDOR", UUID.randomUUID())));
    org.junit.jupiter.api.Assertions.assertEquals(
        400, linkStatus(token, tenantId, documentId, linkBody("WIDGET", vendorId)));

    String detail =
        mvc.perform(
                get("/api/v1/documents/" + documentId)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenantId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.links.length()").value(4))
            .andReturn()
            .getResponse()
            .getContentAsString();
    // Linking changed nothing about the targets.
    org.junit.jupiter.api.Assertions.assertEquals(
        "UNVERIFIED",
        admin.queryForObject(
            "SELECT status FROM public.fourth_parties WHERE id = ?", String.class, fourthPartyId));
    org.junit.jupiter.api.Assertions.assertEquals(
        "Draft",
        admin.queryForObject(
            "SELECT status FROM public.assessments WHERE id = ?", String.class, assessmentId));
    org.junit.jupiter.api.Assertions.assertEquals(
        "Material",
        admin.queryForObject(
            "SELECT materiality FROM public.third_party_arrangements WHERE id = ?",
            String.class,
            arrangementId));
    org.junit.jupiter.api.Assertions.assertEquals(
        "Active",
        admin.queryForObject(
            "SELECT status FROM public.vendors WHERE id = ?", String.class, vendorId));

    // Unlink one: document and the other three links survive; relinking works.
    String vendorLinkId = null;
    for (JsonNode link : json.readTree(detail).get("links")) {
      if ("VENDOR".equals(link.get("targetType").asText())) {
        vendorLinkId = link.get("id").asText();
      }
    }
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                    "/api/v1/documents/" + documentId + "/evidence-links/" + vendorLinkId)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isNoContent());
    mvc.perform(
            get("/api/v1/documents/" + documentId)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.links.length()").value(3));
    org.junit.jupiter.api.Assertions.assertEquals(
        200, linkStatus(token, tenantId, documentId, linkBody("VENDOR", vendorId)));

    // Target filter finds the document through its link.
    mvc.perform(
            get("/api/v1/documents")
                .param("targetType", "ASSESSMENT")
                .param("targetId", assessmentId.toString())
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1));
  }

  @Test
  void crossTenantLinksAndVendorMismatchAreRejected() throws Exception {
    String subjectA = "doc-xlink-a-" + UUID.randomUUID();
    String tokenA = token(subjectA);
    UUID tenantA = tenantWithMember(subjectA);
    UUID vendorA = seedVendor(tenantA);
    UUID otherVendorA = seedVendor(tenantA);
    UUID otherArrangement = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.third_party_arrangements (id, tenant_id, vendor_id, service_name,"
            + " materiality) VALUES (?, ?, ?, 'Other', 'Not Material')",
        otherArrangement,
        tenantA,
        otherVendorA);

    // Document assigned to vendorA at upload.
    String body =
        mvc.perform(
                multipart("/api/v1/documents")
                    .file(new MockMultipartFile("file", "v.txt", "text/plain", "proof".getBytes()))
                    .param("vendorId", vendorA.toString())
                    .header("Authorization", "Bearer " + tokenA)
                    .header("X-Tenant-Id", tenantA))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String documentId = json.readTree(body).get("id").asText();

    // Another vendor's arrangement: vendor mismatch.
    org.junit.jupiter.api.Assertions.assertEquals(
        400, linkStatus(tokenA, tenantA, documentId, linkBody("ARRANGEMENT", otherArrangement)));
    // Its own vendor links fine, and the legacy vendor assignment also matches the target filter.
    org.junit.jupiter.api.Assertions.assertEquals(
        200, linkStatus(tokenA, tenantA, documentId, linkBody("VENDOR", vendorA)));
    mvc.perform(
            get("/api/v1/documents")
                .param("targetType", "VENDOR")
                .param("targetId", vendorA.toString())
                .header("Authorization", "Bearer " + tokenA)
                .header("X-Tenant-Id", tenantA))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1));

    String subjectB = "doc-xlink-b-" + UUID.randomUUID();
    String tokenB = token(subjectB);
    UUID tenantB = tenantWithMember(subjectB);
    UUID vendorB = seedVendor(tenantB);
    // Tenant A cannot link to tenant B's vendor; tenant B cannot touch tenant A's document.
    org.junit.jupiter.api.Assertions.assertEquals(
        404, linkStatus(tokenA, tenantA, documentId, linkBody("VENDOR", vendorB)));
    org.junit.jupiter.api.Assertions.assertEquals(
        404, linkStatus(tokenB, tenantB, documentId, linkBody("VENDOR", vendorB)));
    mvc.perform(
            get("/api/v1/documents/" + documentId + "/evidence-links")
                .header("Authorization", "Bearer " + tokenB)
                .header("X-Tenant-Id", tenantB))
        .andExpect(status().isNotFound());
  }
}
