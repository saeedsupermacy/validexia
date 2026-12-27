package com.validexia.documents.application;

import java.net.URI;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Document storage configuration (M3.12, extended M3.41). Follows the {@code AiProperties} pattern:
 * a compact-constructor record bound from {@code validexia.documents.*} and registered through
 * {@code @EnableConfigurationProperties}.
 *
 * <p>Exactly one adapter is selected by {@code storage-adapter}: {@code local} (default, the M3.12
 * development filesystem adapter) or {@code s3} (the M3.41 S3-compatible object-storage adapter,
 * R2-targeted). Storage is OFF unless {@code storage-enabled=true} AND the selected adapter is
 * fully configured. There is deliberately NO silent fallback: selecting {@code s3} without its
 * endpoint/bucket/credentials reports unconfigured and fails closed — it never writes to local disk
 * instead.
 *
 * <p>Local: {@code storage-base-path} outside the repository and any web-served directory; no
 * default root; no durability claim. Object storage: {@code object-endpoint} (https in production,
 * enforced by the M3.34 validator), {@code object-bucket}, {@code object-region} (R2 uses {@code
 * auto}), {@code object-access-key} and {@code object-secret-key} come from the environment only
 * and are never logged or returned. Live R2 activation is a founder step; this slice ships code and
 * local tests only.
 *
 * <p>{@code max-file-size-bytes} bounds the upload in bytes; {@code max-page-count} bounds PDF
 * extraction work (enforced in {@code PdfPageExtractor}).
 */
@ConfigurationProperties(prefix = "validexia.documents")
public record DocumentStorageProperties(
    boolean storageEnabled,
    @Nullable String storageBasePath,
    long maxFileSizeBytes,
    int maxPageCount,
    @Nullable String storageAdapter,
    @Nullable String objectEndpoint,
    @Nullable String objectBucket,
    @Nullable String objectRegion,
    @Nullable String objectAccessKey,
    @Nullable String objectSecretKey) {

  /** Default upload ceiling: 20 MiB (the pre-M3.12 ceiling, kept). */
  public static final long DEFAULT_MAX_FILE_SIZE_BYTES = 20L * 1024 * 1024;

  /** Default extraction ceiling: 2,000 pages. */
  public static final int DEFAULT_MAX_PAGE_COUNT = 2_000;

  public static final String ADAPTER_LOCAL = "local";
  public static final String ADAPTER_S3 = "s3";

  /**
   * Local-adapter configuration with no object-storage settings. A factory, not a secondary
   * constructor: Spring instantiates configuration-properties records reflectively and a second
   * constructor breaks that (M3.41 CI catch).
   */
  public static DocumentStorageProperties local(
      boolean storageEnabled,
      @Nullable String storageBasePath,
      long maxFileSizeBytes,
      int maxPageCount) {
    return new DocumentStorageProperties(
        storageEnabled,
        storageBasePath,
        maxFileSizeBytes,
        maxPageCount,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  public DocumentStorageProperties {
    // No silent default root: blank stays null and storage reports unconfigured.
    storageBasePath = blankToNull(storageBasePath);
    objectEndpoint = blankToNull(objectEndpoint);
    objectBucket = blankToNull(objectBucket);
    objectAccessKey = blankToNull(objectAccessKey);
    objectSecretKey = blankToNull(objectSecretKey);
    storageAdapter =
        storageAdapter == null || storageAdapter.isBlank()
            ? ADAPTER_LOCAL
            : storageAdapter.trim().toLowerCase(Locale.ROOT);
    objectRegion = objectRegion == null || objectRegion.isBlank() ? "auto" : objectRegion.trim();
    if (maxFileSizeBytes <= 0) {
      maxFileSizeBytes = DEFAULT_MAX_FILE_SIZE_BYTES;
    }
    if (maxPageCount <= 0) {
      maxPageCount = DEFAULT_MAX_PAGE_COUNT;
    }
  }

  private static @Nullable String blankToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  /** True when the S3-compatible object-storage adapter is the selected adapter. */
  public boolean objectStorageSelected() {
    return ADAPTER_S3.equals(storageAdapter);
  }

  /** True when the selected adapter name is one this build implements. */
  public boolean adapterKnown() {
    return ADAPTER_LOCAL.equals(storageAdapter) || ADAPTER_S3.equals(storageAdapter);
  }

  /**
   * Object-storage configuration presence and endpoint shape. Credentials are checked for
   * presence/format only — never validated against a provider here and never logged. An http
   * endpoint is accepted only for a loopback host (local stub tests); production profiles
   * additionally require https via the M3.34 validator.
   */
  public boolean objectStorageConfigured() {
    if (objectEndpoint == null
        || objectBucket == null
        || objectAccessKey == null
        || objectSecretKey == null) {
      return false;
    }
    URI endpoint;
    try {
      endpoint = URI.create(objectEndpoint);
    } catch (IllegalArgumentException e) {
      return false;
    }
    if (endpoint.getHost() == null || endpoint.getUserInfo() != null) {
      return false;
    }
    String scheme =
        endpoint.getScheme() == null ? "" : endpoint.getScheme().toLowerCase(Locale.ROOT);
    if ("https".equals(scheme)) {
      return true;
    }
    String host = endpoint.getHost().toLowerCase(Locale.ROOT);
    return "http".equals(scheme)
        && (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1"));
  }

  /**
   * True only when storage was explicitly enabled AND the selected adapter is fully configured. An
   * unknown adapter name is never configured (fail closed, no local fallback).
   */
  public boolean storageConfigured() {
    if (!storageEnabled) {
      return false;
    }
    if (objectStorageSelected()) {
      return objectStorageConfigured();
    }
    return ADAPTER_LOCAL.equals(storageAdapter) && storageBasePath != null;
  }
}
