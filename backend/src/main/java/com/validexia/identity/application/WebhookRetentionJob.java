package com.validexia.identity.application;

import com.validexia.identity.infrastructure.DirectoryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Daily bounded retention purge (M3.55): expired session revocations and webhook dedup rows older
 * than 30 days. The database function hard-codes both predicates and deletes at most 10,000 webhook
 * rows per invocation, so concurrent instances purging simultaneously is harmless. Initial delay
 * keeps application startup and tests free of purge work.
 */
@Component
@EnableScheduling
public class WebhookRetentionJob {

  private static final Logger log = LoggerFactory.getLogger(WebhookRetentionJob.class);

  private final DirectoryRepository directory;

  public WebhookRetentionJob(DirectoryRepository directory) {
    this.directory = directory;
  }

  @Scheduled(initialDelayString = "PT1H", fixedDelayString = "PT24H")
  public void purge() {
    try {
      directory.purgeExpiredSecurityRows();
      log.info("Webhook/session retention purge completed");
    } catch (RuntimeException e) {
      // Retention is housekeeping: a failed purge retries next cycle and
      // must never take the application down.
      log.warn("Webhook/session retention purge failed: {}", e.getMessage());
    }
  }
}
