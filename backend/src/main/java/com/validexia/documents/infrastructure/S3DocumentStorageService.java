package com.validexia.documents.infrastructure;

import com.validexia.documents.application.DocumentData.UploadCommand;
import com.validexia.documents.application.DocumentStoragePort;
import com.validexia.documents.application.DocumentStorageProperties;
import com.validexia.documents.application.DocumentStorageUnavailableException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.Nullable;

/**
 * S3-compatible object-storage adapter for document bytes (M3.41), targeted at Cloudflare R2 per
 * the M3.33 recommendation. Env-gated and disabled by default: it is only selected when {@code
 * validexia.documents.storage-adapter=s3} AND storage is enabled AND endpoint/bucket/credentials
 * are configured. Selected-but-unconfigured fails closed — there is no silent local fallback.
 *
 * <p>Dependency choice: no AWS SDK. The four operations needed (PUT/GET/HEAD/DELETE on one bucket,
 * path-style addressing) are implemented as AWS Signature Version 4 signed HTTP over the JDK {@link
 * HttpClient}. That keeps the runtime dependency surface unchanged (the AWS SDK v2 S3 client plus
 * its transitive tree would dwarf this slice) at the cost of owning the signing code, which the
 * local stub-server contract tests verify byte-for-byte. Live R2 behaviour is NOT yet verified —
 * activation is a founder step (see docs/deployment/M3.41-storage-adapter.md).
 *
 * <p>Semantics match the local adapter: identical upload validation, opaque tenant-scoped keys,
 * SHA-256 recorded as object metadata and verified on store (HEAD) and read, server-mediated
 * download only (no public or signed URLs are ever produced), bounded timeouts, redirects never
 * followed (a redirect must not carry the Authorization header to another host), and error messages
 * that never contain the endpoint, bucket, key, or credentials.
 */
public class S3DocumentStorageService implements DocumentStoragePort {

  public static final String MODE = "OBJECT_STORAGE";

  public static final String WARNING =
      "Object storage (S3-compatible): files are stored in the configured object-storage bucket "
          + "and served only through this server. Durability and backup depend on the provider "
          + "configuration chosen by the operator.";

  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
  static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

  private static final DateTimeFormatter AMZ_DATE =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
  private static final DateTimeFormatter SCOPE_DATE =
      DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
  private static final String EMPTY_SHA256 =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

  private final DocumentStorageProperties properties;
  private final HttpClient httpClient;
  private final Clock clock;

  public S3DocumentStorageService(DocumentStorageProperties properties) {
    this(
        properties,
        HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build(),
        Clock.systemUTC());
  }

  S3DocumentStorageService(
      DocumentStorageProperties properties, HttpClient httpClient, Clock clock) {
    this.properties = properties;
    this.httpClient = httpClient;
    this.clock = clock;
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
    return properties.storageEnabled()
        && properties.objectStorageSelected()
        && properties.objectStorageConfigured();
  }

  @Override
  public void requireConfigured() {
    if (!configured()) {
      throw new DocumentStorageUnavailableException(
          "document storage is not configured on this server; uploads and downloads are disabled");
    }
  }

  @Override
  public String validate(UploadCommand upload) {
    return DocumentUploadValidator.validate(properties, upload);
  }

  @Override
  public String store(UUID tenantId, UUID documentId, UploadCommand upload) {
    requireConfigured();
    validate(upload);
    String key = tenantId + "/" + documentId + "/" + UUID.randomUUID();
    String sha256 = DocumentUploadValidator.sha256Hex(upload.content());
    HttpResponse<byte[]> put =
        send("PUT", key, upload.content(), sha256, HttpResponse.BodyHandlers.ofByteArray());
    if (put.statusCode() != 200) {
      throw unavailable();
    }
    // Verify what the provider recorded before the key is handed to metadata persistence:
    // size and checksum metadata must match the bytes we sent, or the object is removed.
    HttpResponse<byte[]> head =
        send("HEAD", key, null, null, HttpResponse.BodyHandlers.ofByteArray());
    long recordedSize = head.headers().firstValueAsLong("Content-Length").orElse(-1L);
    String recordedSha = head.headers().firstValue("x-amz-meta-sha256").orElse("");
    if (head.statusCode() != 200
        || recordedSize != upload.content().length
        || !recordedSha.equals(sha256)) {
      deleteObject(key);
      throw unavailable();
    }
    return key;
  }

  @Override
  public byte[] read(UUID tenantId, UUID documentId, String storageKey) {
    requireConfigured();
    if (DocumentUploadValidator.keySegment(tenantId, documentId, storageKey) == null) {
      throw unavailable();
    }
    HttpResponse<InputStream> response =
        send("GET", storageKey, null, null, HttpResponse.BodyHandlers.ofInputStream());
    if (response.statusCode() != 200) {
      closeQuietly(response.body());
      throw unavailable();
    }
    byte[] content;
    try (InputStream body = response.body()) {
      // Bounded read: a stored object larger than the upload ceiling is corrupt by definition
      // (it could not have entered through this adapter) and must not exhaust memory.
      content =
          body.readNBytes((int) Math.min(properties.maxFileSizeBytes() + 1, Integer.MAX_VALUE));
    } catch (IOException e) {
      throw unavailable();
    }
    if (content.length > properties.maxFileSizeBytes()) {
      throw unavailable();
    }
    String recordedSha = response.headers().firstValue("x-amz-meta-sha256").orElse(null);
    if (recordedSha != null && !recordedSha.equals(DocumentUploadValidator.sha256Hex(content))) {
      throw unavailable();
    }
    return content;
  }

  @Override
  public boolean exists(UUID tenantId, UUID documentId, String storageKey) {
    if (!configured()
        || DocumentUploadValidator.keySegment(tenantId, documentId, storageKey) == null) {
      return false;
    }
    try {
      HttpResponse<byte[]> head =
          send("HEAD", storageKey, null, null, HttpResponse.BodyHandlers.ofByteArray());
      return head.statusCode() == 200;
    } catch (DocumentStorageUnavailableException e) {
      return false;
    }
  }

  @Override
  public boolean delete(UUID tenantId, UUID documentId, String storageKey) {
    if (!configured()
        || DocumentUploadValidator.keySegment(tenantId, documentId, storageKey) == null) {
      return false;
    }
    return deleteObject(storageKey);
  }

  private boolean deleteObject(String key) {
    try {
      HttpResponse<byte[]> response =
          send("DELETE", key, null, null, HttpResponse.BodyHandlers.ofByteArray());
      int status = response.statusCode();
      // S3 DELETE is idempotent: 404 means the bytes are already gone, which is the goal.
      return status == 200 || status == 204 || status == 404;
    } catch (DocumentStorageUnavailableException e) {
      return false;
    }
  }

  private <T> HttpResponse<T> send(
      String method,
      String key,
      byte @Nullable [] body,
      @Nullable String metadataSha256,
      HttpResponse.BodyHandler<T> handler) {
    URI uri = objectUri(key);
    byte[] payload = body == null ? new byte[0] : body;
    String payloadHash = body == null ? EMPTY_SHA256 : DocumentUploadValidator.sha256Hex(payload);
    var instant = clock.instant();
    String amzDate = AMZ_DATE.format(instant);
    String scopeDate = SCOPE_DATE.format(instant);
    String region = java.util.Objects.requireNonNull(properties.objectRegion());
    String host = uri.getAuthority();

    StringBuilder canonicalHeaders =
        new StringBuilder()
            .append("host:")
            .append(host)
            .append('\n')
            .append("x-amz-content-sha256:")
            .append(payloadHash)
            .append('\n')
            .append("x-amz-date:")
            .append(amzDate)
            .append('\n');
    String signedHeaders = "host;x-amz-content-sha256;x-amz-date";
    if (metadataSha256 != null) {
      canonicalHeaders.append("x-amz-meta-sha256:").append(metadataSha256).append('\n');
      signedHeaders = signedHeaders + ";x-amz-meta-sha256";
    }
    String canonicalRequest =
        method
            + "\n"
            + uri.getRawPath()
            + "\n\n"
            + canonicalHeaders
            + "\n"
            + signedHeaders
            + "\n"
            + payloadHash;
    String scope = scopeDate + "/" + region + "/s3/aws4_request";
    String stringToSign =
        "AWS4-HMAC-SHA256\n"
            + amzDate
            + "\n"
            + scope
            + "\n"
            + DocumentUploadValidator.sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
    String signature = HexFormat.of().formatHex(hmac(signingKey(scopeDate, region), stringToSign));
    String authorization =
        "AWS4-HMAC-SHA256 Credential="
            + properties.objectAccessKey()
            + "/"
            + scope
            + ", SignedHeaders="
            + signedHeaders
            + ", Signature="
            + signature;

    HttpRequest.Builder request =
        HttpRequest.newBuilder(uri)
            .timeout(REQUEST_TIMEOUT)
            .header("Authorization", authorization)
            .header("x-amz-content-sha256", payloadHash)
            .header("x-amz-date", amzDate);
    if (metadataSha256 != null) {
      request.header("x-amz-meta-sha256", metadataSha256);
    }
    switch (method) {
      case "PUT" -> request.PUT(HttpRequest.BodyPublishers.ofByteArray(payload));
      case "DELETE" -> request.DELETE();
      case "HEAD" -> request.method("HEAD", HttpRequest.BodyPublishers.noBody());
      default -> request.GET();
    }
    try {
      return httpClient.send(request.build(), handler);
    } catch (IOException e) {
      throw unavailable();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw unavailable();
    }
  }

  private URI objectUri(String key) {
    String endpoint = java.util.Objects.requireNonNull(properties.objectEndpoint());
    String base = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
    StringBuilder path =
        new StringBuilder(base)
            .append('/')
            .append(encodeSegment(java.util.Objects.requireNonNull(properties.objectBucket())));
    for (String segment : key.split("/", -1)) {
      path.append('/').append(encodeSegment(segment));
    }
    return URI.create(path.toString());
  }

  /** RFC 3986 unreserved characters pass through; everything else is percent-encoded. */
  private static String encodeSegment(String segment) {
    StringBuilder encoded = new StringBuilder();
    for (byte b : segment.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xff;
      boolean unreserved =
          (c >= 'A' && c <= 'Z')
              || (c >= 'a' && c <= 'z')
              || (c >= '0' && c <= '9')
              || c == '-'
              || c == '_'
              || c == '.'
              || c == '~';
      if (unreserved) {
        encoded.append((char) c);
      } else {
        encoded.append('%').append(String.format(Locale.ROOT, "%02X", c));
      }
    }
    return encoded.toString();
  }

  private byte[] signingKey(String scopeDate, String region) {
    byte[] key =
        hmac(("AWS4" + properties.objectSecretKey()).getBytes(StandardCharsets.UTF_8), scopeDate);
    key = hmac(key, region);
    key = hmac(key, "s3");
    return hmac(key, "aws4_request");
  }

  private static byte[] hmac(byte[] key, String data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new IllegalStateException("HmacSHA256 is unavailable", e);
    }
  }

  private static void closeQuietly(@Nullable InputStream body) {
    if (body != null) {
      try {
        body.close();
      } catch (IOException ignored) {
        // The operation already failed; nothing useful can be done with a close failure.
      }
    }
  }

  private static DocumentStorageUnavailableException unavailable() {
    return new DocumentStorageUnavailableException("the stored file is unavailable on this server");
  }
}
