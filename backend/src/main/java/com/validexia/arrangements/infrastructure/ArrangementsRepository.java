package com.validexia.arrangements.infrastructure;

import com.validexia.arrangements.application.ArrangementData;
import com.validexia.platform.tenancy.TenantContext;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The arrangements module's only door to its table. Every method calls a SECURITY DEFINER function
 * from migration V18; the application role holds no direct grants on the arrangements table. Each
 * call runs in its own transaction opened through the tenant-aware transaction manager, with the
 * tenant context set first — the same pattern {@code VendorsRepository} uses, so {@code
 * app.tenant_id} is the transaction's first statement and the functions' fail-closed tenant guard
 * sees it.
 */
@Repository
public class ArrangementsRepository {

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public ArrangementsRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public UUID createArrangement(
      UUID tenantId,
      UUID userId,
      UUID vendorId,
      String serviceName,
      @Nullable String businessFunction,
      @Nullable String description,
      String materiality,
      @Nullable String materialityBasis,
      @Nullable UUID ownerUserId,
      @Nullable String status,
      @Nullable LocalDate startDate,
      @Nullable LocalDate endDate) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.queryForObject(
                "SELECT public.create_arrangement(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.class,
                tenantId,
                vendorId,
                serviceName,
                businessFunction,
                description,
                materiality,
                materialityBasis,
                ownerUserId,
                status,
                startDate,
                endDate));
  }

  /** Full-replace update of every mutable field, including the linked vendor. */
  public boolean updateArrangement(
      UUID tenantId,
      UUID userId,
      UUID arrangementId,
      UUID vendorId,
      String serviceName,
      @Nullable String businessFunction,
      @Nullable String description,
      String materiality,
      @Nullable String materialityBasis,
      @Nullable UUID ownerUserId,
      String status,
      @Nullable LocalDate startDate,
      @Nullable LocalDate endDate) {
    return inTenant(
        tenantId,
        userId,
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    "SELECT public.update_arrangement(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    Boolean.class,
                    tenantId,
                    arrangementId,
                    vendorId,
                    serviceName,
                    businessFunction,
                    description,
                    materiality,
                    materialityBasis,
                    ownerUserId,
                    status,
                    startDate,
                    endDate)));
  }

  public Optional<ArrangementData> getArrangement(UUID tenantId, UUID userId, UUID arrangementId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc
                .query(
                    "SELECT * FROM public.get_arrangement(?, ?)",
                    ArrangementsRepository::mapArrangement,
                    tenantId,
                    arrangementId)
                .stream()
                .findFirst());
  }

  public List<ArrangementData> listArrangements(UUID tenantId, UUID userId) {
    return inTenant(
        tenantId,
        userId,
        () ->
            jdbc.query(
                "SELECT * FROM public.list_arrangements(?)",
                ArrangementsRepository::mapArrangement,
                tenantId));
  }

  private static ArrangementData mapArrangement(ResultSet rs, int row) throws SQLException {
    return new ArrangementData(
        rs.getObject("id", UUID.class),
        rs.getObject("vendor_id", UUID.class),
        rs.getString("service_name"),
        rs.getString("business_function"),
        rs.getString("description"),
        rs.getString("materiality"),
        rs.getString("materiality_basis"),
        rs.getObject("owner_user_id", UUID.class),
        rs.getString("status"),
        rs.getObject("start_date", LocalDate.class),
        rs.getObject("end_date", LocalDate.class),
        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
        toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
  }

  private <T> T inTenant(UUID tenantId, @Nullable UUID userId, Supplier<T> work) {
    TenantContext.set(tenantId.toString(), userId == null ? null : userId.toString());
    try {
      return transactions.execute(tx -> work.get());
    } finally {
      TenantContext.clear();
    }
  }

  private static Instant toInstant(@Nullable OffsetDateTime value) {
    return value == null ? Instant.EPOCH : value.toInstant();
  }
}
