package com.validexia.platform.config;

import com.validexia.platform.security.TokenBucketRateLimiter;
import com.validexia.platform.tenancy.TenantTransactionManager;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration
public class PlatformConfig {

  /** The single transaction manager for the app: tenant-context aware, per M02-1 v2.6 §1. */
  @Bean
  public PlatformTransactionManager transactionManager(DataSource dataSource) {
    TenantTransactionManager manager = new TenantTransactionManager(dataSource);
    // Savepoint (nested) transactions let M3.19 decision execution run a domain
    // operation inside the execution transaction and still record a FAILED /
    // BLOCKED outcome when the domain operation refuses, instead of losing the
    // outcome record to a full rollback. REQUIRED propagation is unchanged.
    manager.setNestedTransactionAllowed(true);
    return manager;
  }

  @Bean
  public Clock clock() {
    return Clock.systemUTC();
  }

  /** M3.50 (F-02): the shared in-process token-bucket limiter behind both rate-limit filters. */
  @Bean
  public TokenBucketRateLimiter tokenBucketRateLimiter(
      Clock clock, RateLimitProperties properties) {
    return new TokenBucketRateLimiter(clock, properties.maxBuckets());
  }
}
