package com.validexia.tenantdeletion.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Daily tenant-deletion purge (M3.56): tenants past their 30-day grace period have storage objects
 * deleted through the adapter, then rows hard-deleted with a minimal tombstone. Bounded per
 * invocation and idempotent, so concurrent instances are harmless. Initial delay keeps startup and
 * tests free of purge work.
 */
@Component
public class TenantDeletionPurgeJob {

  private static final Logger log = LoggerFactory.getLogger(TenantDeletionPurgeJob.class);

  private final TenantDeletionService deletions;

  public TenantDeletionPurgeJob(TenantDeletionService deletions) {
    this.deletions = deletions;
  }

  @Scheduled(initialDelayString = "PT1H", fixedDelayString = "PT24H")
  public void purge() {
    try {
      int purged = deletions.purgeDueTenants();
      if (purged > 0) {
        log.info("Tenant deletion purge completed: {} tenant(s) purged", purged);
      }
    } catch (RuntimeException e) {
      log.warn("Tenant deletion purge failed: {}", e.getMessage());
    }
  }
}
