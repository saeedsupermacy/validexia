package com.validexia.reporting.infrastructure;

import com.validexia.platform.tenancy.TenantContext;
import com.validexia.reporting.application.ReportingData.AggregateRow;
import com.validexia.reporting.application.ReportingData.Filters;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The reporting module's only door to the database. Each report calls one read-only SECURITY
 * DEFINER aggregate function from migration V27 (the function name comes from the service's
 * allowlisted report definition, never from request input); the application role holds no direct
 * grants on the source tables. Calls run through the tenant-aware transaction manager with the
 * tenant context set first, so the functions' fail-closed tenant guard sees it.
 */
@Repository
public class ReportingRepository {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public ReportingRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public List<AggregateRow> aggregate(
      UUID tenantId, UUID userId, String functionName, Filters filters) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT section, bucket_key, bucket_label, metric_value, numerator, denominator"
                    + " FROM public."
                    + functionName
                    + "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                (rs, rowNum) ->
                    new AggregateRow(
                        rs.getString("section"),
                        rs.getString("bucket_key"),
                        rs.getString("bucket_label"),
                        rs.getLong("metric_value"),
                        rs.getObject("numerator", Long.class),
                        rs.getObject("denominator", Long.class)),
                tenantId,
                toOffset(filters.from()),
                toOffset(filters.to()),
                filters.vendorId(),
                filters.arrangementId(),
                filters.fourthPartyId(),
                filters.systemId(),
                filters.status(),
                filters.severity(),
                filters.ownerUserId(),
                filters.targetType(),
                filters.eventSource()));
  }

  private <T> T inTenant(UUID tenantId, UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }

  private static @Nullable OffsetDateTime toOffset(@Nullable Instant value) {
    return value == null ? null : OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
  }
}
