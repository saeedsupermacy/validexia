package com.validexia.documents.application;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Document storage configuration (M3.12). Follows the {@code AiProperties} pattern: a
 * compact-constructor record bound from {@code validexia.documents.*} and registered through
 * {@code @EnableConfigurationProperties}.
 *
 * <p>Local filesystem storage is a DEVELOPMENT adapter and is OFF unless explicitly configured:
 * both {@code validexia.documents.storage-enabled=true} AND a non-blank {@code
 * validexia.documents.storage-base-path} (outside the repository and any web-served directory) must
 * be set. There is deliberately NO default root and no silent fallback — an unconfigured deployment
 * rejects uploads and downloads with an explicit error while document metadata and evidence links
 * stay readable. Local storage makes no durability, availability, backup, or malware-scanning
 * claim; durable object storage is a founder-gated production decision.
 *
 * <p>{@code max-file-size-bytes} bounds the upload in bytes; {@code max-page-count} bounds the work
 * PDF extraction is allowed to do. The byte ceiling alone does not bound work — a small PDF can
 * declare a very large page tree — so the page ceiling is enforced separately, in {@code
 * PdfPageExtractor}, before any per-page allocation or text extraction begins.
 */
@ConfigurationProperties(prefix = "validexia.documents")
public record DocumentStorageProperties(
    boolean storageEnabled,
    @Nullable String storageBasePath,
    long maxFileSizeBytes,
    int maxPageCount) {

  /** Default upload ceiling: 20 MiB (the pre-M3.12 ceiling, kept). */
  public static final long DEFAULT_MAX_FILE_SIZE_BYTES = 20L * 1024 * 1024;

  /**
   * Default extraction ceiling: 2,000 pages. Far above a real security questionnaire or SOC 2
   * report, far below the counts at which per-page extraction stops being a bounded operation.
   */
  public static final int DEFAULT_MAX_PAGE_COUNT = 2_000;

  public DocumentStorageProperties {
    // No silent default root: blank stays null and storage reports unconfigured.
    if (storageBasePath != null && storageBasePath.isBlank()) {
      storageBasePath = null;
    }
    if (maxFileSizeBytes <= 0) {
      maxFileSizeBytes = DEFAULT_MAX_FILE_SIZE_BYTES;
    }
    if (maxPageCount <= 0) {
      maxPageCount = DEFAULT_MAX_PAGE_COUNT;
    }
  }

  /** True only when storage was explicitly enabled AND a root was explicitly configured. */
  public boolean storageConfigured() {
    return storageEnabled && storageBasePath != null;
  }
}
