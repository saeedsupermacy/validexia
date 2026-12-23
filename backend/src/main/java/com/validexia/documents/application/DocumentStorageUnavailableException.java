package com.validexia.documents.application;

/**
 * Raised when document bytes cannot be stored or read because local development storage is not
 * configured, or the stored file is missing/unreadable. The message is safe to return to the
 * caller: it never contains file system paths or storage keys.
 */
public final class DocumentStorageUnavailableException extends RuntimeException {

  public DocumentStorageUnavailableException(String message) {
    super(message);
  }
}
