package com.validexia.documents.infrastructure;

import com.validexia.documents.application.DocumentStoragePort;
import com.validexia.documents.application.DocumentStorageProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Selects the single document-storage adapter (M3.41). {@code storage-adapter=s3} selects the
 * S3-compatible object-storage adapter; anything else selects the local development adapter, whose
 * {@code configured()} stays false for an unknown adapter name — a typo fails closed with
 * uploads/downloads disabled, never silently writes to local disk under a misread configuration.
 * Selection is configuration-only: no network call is made at startup.
 */
@Configuration
public class DocumentStorageConfiguration {

  @Bean
  DocumentStoragePort documentStoragePort(DocumentStorageProperties properties) {
    if (properties.objectStorageSelected()) {
      return new S3DocumentStorageService(properties);
    }
    return new DocumentStorageService(properties);
  }
}
