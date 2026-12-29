package com.validexia.dataexport.infrastructure;

import com.validexia.platform.tenancy.TenantContext;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The tenant data export module's only door to the database: one read-only SECURITY DEFINER
 * function from migration V43, owned by the table-less reporting owner. The function enforces the
 * fail-closed tenant/actor context guard and active-owner authority in the database; the
 * application role holds no direct grants on the source tables.
 */
@Repository
public class TenantDataExportRepository {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public TenantDataExportRepository(
      JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /** Raw sections JSON (jsonb text) for the tenant, each section bounded to {@code maxRows + 1}. */
  public String exportSections(UUID tenantId, UUID userId, int maxRows) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.export_tenant_data(?, ?, ?)::text",
                String.class,
                tenantId,
                userId,
                maxRows));
  }

  private <T> T inTenant(UUID tenantId, UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }
}
