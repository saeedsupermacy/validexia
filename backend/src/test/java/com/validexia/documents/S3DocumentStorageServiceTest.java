package com.validexia.documents;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.validexia.documents.application.DocumentData.UploadCommand;
import com.validexia.documents.application.DocumentStoragePort;
import com.validexia.documents.application.DocumentStorageProperties;
import com.validexia.documents.application.DocumentStorageUnavailableException;
import com.validexia.documents.infrastructure.DocumentStorageService;
import com.validexia.documents.infrastructure.S3DocumentStorageService;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * M3.41 S3-compatible adapter contract tests against a local in-memory stub HTTP server. The stub
 * independently recomputes the AWS Signature Version 4 signature of every request, so signing bugs
 * fail here rather than at a provider. No network beyond loopback, no real credentials (synthetic
 * fixtures only), and live R2 remains unverified until founder activation.
 */
class S3DocumentStorageServiceTest {

  private static final String ACCESS_KEY = "test-access-key-fixture";
  private static final String SECRET_KEY = "test-secret-key-fixture-not-real";
  private static final String BUCKET = "validexia-test-bucket";

  private final UUID tenantId = UUID.randomUUID();
  private final UUID documentId = UUID.randomUUID();
  private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
  private final Map<String, String> metadataSha = new ConcurrentHashMap<>();
  private final AtomicInteger signatureFailures = new AtomicInteger();
  private final AtomicBoolean failAll = new AtomicBoolean();
  private final AtomicBoolean corruptHeadMetadata = new AtomicBoolean();

  private HttpServer server;
  private String endpoint;

  @BeforeEach
  void startStub() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::handle);
    server.start();
    endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterEach
  void stopStub() {
    server.stop(0);
  }

  private DocumentStorageProperties s3Properties() {
    return new DocumentStorageProperties(
        true, null, 20_000_000, 2_000, "s3", endpoint, BUCKET, "auto", ACCESS_KEY, SECRET_KEY);
  }

  private S3DocumentStorageService service() {
    return new S3DocumentStorageService(s3Properties());
  }

  private static UploadCommand textUpload(String content) {
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    return new UploadCommand("notes.txt", "text/plain", bytes.length, bytes);
  }

  @Test
  void putGetExistsDeleteRoundTripWithVerifiedSignatures() {
    S3DocumentStorageService service = service();
    assertTrue(service.configured());
    assertEquals("OBJECT_STORAGE", service.mode());
    String key = service.store(tenantId, documentId, textUpload("hello object storage\n"));
    assertTrue(key.startsWith(tenantId + "/" + documentId + "/"));
    assertFalse(key.contains("notes.txt"));
    assertFalse(key.contains("http"));
    assertTrue(service.exists(tenantId, documentId, key));
    assertArrayEquals(
        "hello object storage\n".getBytes(StandardCharsets.UTF_8),
        service.read(tenantId, documentId, key));
    assertTrue(service.delete(tenantId, documentId, key));
    assertFalse(service.exists(tenantId, documentId, key));
    assertEquals(0, signatureFailures.get(), "every request signature must verify");
  }

  @Test
  void missingObjectIsExplicitlyUnavailable() {
    S3DocumentStorageService service = service();
    String missing = tenantId + "/" + documentId + "/" + UUID.randomUUID();
    assertFalse(service.exists(tenantId, documentId, missing));
    assertThrows(
        DocumentStorageUnavailableException.class,
        () -> service.read(tenantId, documentId, missing));
    // DELETE is idempotent in S3 semantics: already-gone is removal-complete.
    assertTrue(service.delete(tenantId, documentId, missing));
  }

  @Test
  void corruptStoredBytesFailChecksumOnRead() {
    S3DocumentStorageService service = service();
    String key = service.store(tenantId, documentId, textUpload("original\n"));
    objects.put("/" + BUCKET + "/" + key, "tampered!\n".getBytes(StandardCharsets.UTF_8));
    assertThrows(
        DocumentStorageUnavailableException.class, () -> service.read(tenantId, documentId, key));
  }

  @Test
  void storeVerifiesRecordedChecksumAndRemovesMismatchedObject() {
    corruptHeadMetadata.set(true);
    S3DocumentStorageService service = service();
    assertThrows(
        DocumentStorageUnavailableException.class,
        () -> service.store(tenantId, documentId, textUpload("hello\n")));
    assertTrue(objects.isEmpty(), "mismatched object must be removed, not orphaned");
  }

  @Test
  void providerFailureIsExplicit503ShapedAndLeaksNothing() {
    failAll.set(true);
    S3DocumentStorageService service = service();
    DocumentStorageUnavailableException failure =
        assertThrows(
            DocumentStorageUnavailableException.class,
            () -> service.store(tenantId, documentId, textUpload("hello\n")));
    String message = failure.getMessage();
    assertFalse(message.contains(SECRET_KEY));
    assertFalse(message.contains(ACCESS_KEY));
    assertFalse(message.contains(BUCKET));
    assertFalse(message.contains(endpoint));
    assertFalse(message.contains(tenantId.toString()));
  }

  @Test
  void keysForAnotherTenantOrDocumentAreRefused() {
    S3DocumentStorageService service = service();
    String key = service.store(tenantId, documentId, textUpload("hello\n"));
    UUID otherTenant = UUID.randomUUID();
    assertFalse(service.exists(otherTenant, documentId, key));
    assertThrows(
        DocumentStorageUnavailableException.class,
        () -> service.read(otherTenant, documentId, key));
    assertFalse(service.delete(otherTenant, documentId, key));
    assertTrue(service.exists(tenantId, documentId, key));
  }

  @Test
  void selectedButUnconfiguredFailsClosedWithNoLocalFallback(@TempDir Path base) {
    // s3 selected, local root present, credentials missing: must NOT write to local disk.
    DocumentStorageProperties missingCredentials =
        new DocumentStorageProperties(
            true, base.toString(), 0, 0, "s3", endpoint, BUCKET, "auto", ACCESS_KEY, null);
    S3DocumentStorageService service = new S3DocumentStorageService(missingCredentials);
    assertFalse(service.configured());
    assertThrows(
        DocumentStorageUnavailableException.class,
        () -> service.store(tenantId, documentId, textUpload("hello\n")));
    assertTrue(Files.notExists(base.resolve(tenantId.toString())));

    // Disabled, http non-loopback endpoint, and unknown adapter are all unconfigured.
    assertFalse(
        new S3DocumentStorageService(
                new DocumentStorageProperties(
                    false, null, 0, 0, "s3", endpoint, BUCKET, "auto", ACCESS_KEY, SECRET_KEY))
            .configured());
    assertFalse(
        new DocumentStorageProperties(
                true,
                null,
                0,
                0,
                "s3",
                "http://storage.example.org",
                BUCKET,
                "auto",
                ACCESS_KEY,
                SECRET_KEY)
            .storageConfigured());
    assertTrue(
        new DocumentStorageProperties(
                true,
                null,
                0,
                0,
                "s3",
                "https://account.r2.cloudflarestorage.com",
                BUCKET,
                "auto",
                ACCESS_KEY,
                SECRET_KEY)
            .storageConfigured());
    DocumentStorageProperties unknown =
        new DocumentStorageProperties(
            true, base.toString(), 0, 0, "gcs", null, null, null, null, null);
    assertFalse(unknown.storageConfigured());
    assertFalse(new DocumentStorageService(unknown).configured());
  }

  @Test
  void bothAdaptersSatisfyTheSameContract(@TempDir Path base) {
    DocumentStoragePort local =
        new DocumentStorageService(
            DocumentStorageProperties.local(true, base.toString(), 20_000_000, 2_000));
    for (DocumentStoragePort adapter : new DocumentStoragePort[] {local, service()}) {
      assertTrue(adapter.configured(), adapter.mode());
      String key = adapter.store(tenantId, documentId, textUpload("contract\n"));
      assertTrue(adapter.exists(tenantId, documentId, key), adapter.mode());
      assertArrayEquals(
          "contract\n".getBytes(StandardCharsets.UTF_8), adapter.read(tenantId, documentId, key));
      String missing = tenantId + "/" + documentId + "/" + UUID.randomUUID();
      assertFalse(adapter.exists(tenantId, documentId, missing), adapter.mode());
      assertThrows(
          DocumentStorageUnavailableException.class,
          () -> adapter.read(tenantId, documentId, missing));
      assertTrue(adapter.delete(tenantId, documentId, key), adapter.mode());
      assertFalse(adapter.exists(tenantId, documentId, key), adapter.mode());
    }
  }

  // --- Stub S3 server -------------------------------------------------------

  private void handle(HttpExchange exchange) throws IOException {
    byte[] body = exchange.getRequestBody().readAllBytes();
    if (!verifySignature(exchange, body)) {
      signatureFailures.incrementAndGet();
      respond(exchange, 403, new byte[0]);
      return;
    }
    if (failAll.get()) {
      respond(exchange, 500, new byte[0]);
      return;
    }
    String path = exchange.getRequestURI().getRawPath();
    switch (exchange.getRequestMethod()) {
      case "PUT" -> {
        objects.put(path, body);
        String meta = exchange.getRequestHeaders().getFirst("x-amz-meta-sha256");
        if (meta != null) {
          metadataSha.put(path, meta);
        }
        respond(exchange, 200, new byte[0]);
      }
      case "GET" -> {
        byte[] stored = objects.get(path);
        if (stored == null) {
          respond(exchange, 404, new byte[0]);
        } else {
          String meta = metadataSha.get(path);
          if (meta != null) {
            exchange.getResponseHeaders().set("x-amz-meta-sha256", meta);
          }
          respond(exchange, 200, stored);
        }
      }
      case "HEAD" -> {
        byte[] stored = objects.get(path);
        if (stored == null) {
          respond(exchange, 404, new byte[0]);
        } else {
          String meta = corruptHeadMetadata.get() ? "0".repeat(64) : metadataSha.get(path);
          if (meta != null) {
            exchange.getResponseHeaders().set("x-amz-meta-sha256", meta);
          }
          exchange.getResponseHeaders().set("Content-Length", String.valueOf(stored.length));
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        }
      }
      case "DELETE" -> {
        objects.remove(path);
        metadataSha.remove(path);
        respond(exchange, 204, new byte[0]);
      }
      default -> respond(exchange, 405, new byte[0]);
    }
  }

  private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
    exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    if (body.length > 0) {
      exchange.getResponseBody().write(body);
    }
    exchange.close();
  }

  /** Independent SigV4 verification, recomputed from the wire request. */
  private boolean verifySignature(HttpExchange exchange, byte[] body) {
    try {
      String authorization = exchange.getRequestHeaders().getFirst("Authorization");
      String amzDate = exchange.getRequestHeaders().getFirst("x-amz-date");
      String payloadHash = exchange.getRequestHeaders().getFirst("x-amz-content-sha256");
      if (authorization == null || amzDate == null || payloadHash == null) {
        return false;
      }
      if (!payloadHash.equals(sha256Hex(body))) {
        return false;
      }
      String signedHeaders = null;
      String signature = null;
      for (String part : authorization.substring("AWS4-HMAC-SHA256 ".length()).split(", ")) {
        if (part.startsWith("SignedHeaders=")) {
          signedHeaders = part.substring("SignedHeaders=".length());
        } else if (part.startsWith("Signature=")) {
          signature = part.substring("Signature=".length());
        }
      }
      if (signedHeaders == null || signature == null) {
        return false;
      }
      StringBuilder canonicalHeaders = new StringBuilder();
      for (String header : signedHeaders.split(";")) {
        String value =
            header.equals("host")
                ? exchange.getRequestHeaders().getFirst("Host")
                : exchange.getRequestHeaders().getFirst(header);
        if (value == null) {
          return false;
        }
        canonicalHeaders.append(header).append(':').append(value.trim()).append('\n');
      }
      String canonicalRequest =
          exchange.getRequestMethod()
              + "\n"
              + exchange.getRequestURI().getRawPath()
              + "\n\n"
              + canonicalHeaders
              + "\n"
              + signedHeaders
              + "\n"
              + payloadHash;
      String scopeDate = amzDate.substring(0, 8);
      String scope = scopeDate + "/auto/s3/aws4_request";
      String stringToSign =
          "AWS4-HMAC-SHA256\n"
              + amzDate
              + "\n"
              + scope
              + "\n"
              + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
      byte[] key = hmac(("AWS4" + SECRET_KEY).getBytes(StandardCharsets.UTF_8), scopeDate);
      key = hmac(key, "auto");
      key = hmac(key, "s3");
      key = hmac(key, "aws4_request");
      return signature.equals(HexFormat.of().formatHex(hmac(key, stringToSign)));
    } catch (Exception e) {
      return false;
    }
  }

  private static String sha256Hex(byte[] content) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
  }

  private static byte[] hmac(byte[] key, String data) throws Exception {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key, "HmacSHA256"));
    return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
  }
}
