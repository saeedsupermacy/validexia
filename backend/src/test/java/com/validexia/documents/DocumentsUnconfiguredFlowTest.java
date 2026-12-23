package com.validexia.documents;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.validexia.identity.infrastructure.DirectoryRepository;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import com.validexia.support.TestTokens;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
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
 * M3.12 fail-closed storage: with no explicit storage configuration there is NO silent default root
 * — uploads and downloads are disabled with an explicit error, while document metadata and the
 * storage-status endpoint stay readable.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test",
      "validexia.documents.storage-enabled=false",
      "validexia.documents.storage-base-path="
    })
@AutoConfigureMockMvc
@Import(TestClerkConfig.class)
class DocumentsUnconfiguredFlowTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired MockMvc mvc;
  @Autowired DirectoryRepository directory;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  private String token(String subject) throws Exception {
    return TestTokens.mint(
        TestClerkConfig.key(), Instant.now(), 60, Map.of("sub", subject, "sid", "s-" + subject));
  }

  @Test
  void unconfiguredStorageDisablesUploadAndDownloadButMetadataStaysReadable() throws Exception {
    String subject = "doc-unconfigured-" + UUID.randomUUID();
    String token = token(subject);
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'Unconfigured Tenant', ?)",
        tenantId,
        "t-" + tenantId);
    mvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk());
    UUID userId = directory.findUser(subject).orElseThrow().userId();
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, 'admin')",
        userId,
        tenantId);

    // A pre-existing metadata row (as if storage was configured when it was uploaded).
    UUID documentId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.documents (id, tenant_id, file_name, file_type, file_size, sha256,"
            + " storage_key, processing_status, page_count, uploaded_by_user_id)"
            + " VALUES (?, ?, 'old.txt', 'text/plain', 5, 'abc', ?, 'Ready', 0, ?)",
        documentId,
        tenantId,
        tenantId + "/" + documentId + "/opaque",
        userId);

    mvc.perform(
            get("/api/v1/documents/storage-status")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.configured").value(false))
        .andExpect(jsonPath("$.mode").value("LOCAL_DEVELOPMENT"));

    mvc.perform(
            multipart("/api/v1/documents")
                .file(new MockMultipartFile("file", "new.txt", "text/plain", "hello".getBytes()))
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("DOCUMENT_STORAGE_NOT_CONFIGURED"));

    // Metadata and detail remain readable; only the bytes are unavailable.
    mvc.perform(
            get("/api/v1/documents")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.items[0].fileName").value("old.txt"));
    mvc.perform(
            get("/api/v1/documents/" + documentId)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.links.length()").value(0));
    mvc.perform(
            get("/api/v1/documents/" + documentId + "/download")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", tenantId))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("DOCUMENT_FILE_UNAVAILABLE"));
  }
}
