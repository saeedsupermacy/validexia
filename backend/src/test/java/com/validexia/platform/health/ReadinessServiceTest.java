package com.validexia.platform.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.validexia.platform.config.ClerkProperties;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;

/**
 * M3.36 readiness semantics: component statuses only (never values), disabled storage and
 * uncheckable migrations do not fail readiness, a down database or missing auth configuration does,
 * and a hanging database check is bounded instead of piling up probe threads.
 */
class ReadinessServiceTest {

  private static final String SECRET_ISSUER = "https://clerk.secret-tenant.example";

  private ClerkProperties clerk(String issuer, String jwksUrl, List<String> parties) {
    return new ClerkProperties(
        issuer, jwksUrl, parties, 120, 5, "whsec_test", "sk_test_x", null, 5000);
  }

  private ClerkProperties configuredClerk() {
    return clerk(
        SECRET_ISSUER,
        SECRET_ISSUER + "/.well-known/jwks.json",
        List.of("https://app.validexia.test"));
  }

  private DataSource workingDataSource() throws Exception {
    DataSource dataSource = mock(DataSource.class);
    Connection connection = mock(Connection.class);
    Statement statement = mock(Statement.class);
    when(dataSource.getConnection()).thenReturn(connection);
    when(connection.createStatement()).thenReturn(statement);
    when(statement.execute("SELECT 1")).thenReturn(true);
    return dataSource;
  }

  @SuppressWarnings("unchecked")
  private ObjectProvider<Flyway> flywayProvider(Flyway flyway) {
    ObjectProvider<Flyway> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(flyway);
    return provider;
  }

  private ReadinessService service(
      DataSource dataSource, ClerkProperties clerk, MockEnvironment environment, Flyway flyway) {
    return new ReadinessService(dataSource, clerk, environment, flywayProvider(flyway));
  }

  @Test
  void readyWhenDatabaseAndAuthAreConfiguredAndStorageIsDisabled() throws Exception {
    ReadinessService.Readiness readiness =
        service(workingDataSource(), configuredClerk(), new MockEnvironment(), null).check();

    assertTrue(readiness.ready());
    assertEquals("UP", readiness.components().get("database"));
    // No Flyway bean (disabled / externally migrated): visible UNKNOWN, not a failure.
    assertEquals("UNKNOWN", readiness.components().get("migrations"));
    assertEquals("UP", readiness.components().get("auth"));
    assertEquals("DISABLED", readiness.components().get("storage"));
    // Statuses only: no configured value ever appears in the result.
    assertFalse(readiness.components().toString().contains("secret-tenant"));
  }

  @Test
  void databaseDownFailsReadinessWithoutLeakingConnectionDetail() throws Exception {
    DataSource dataSource = mock(DataSource.class);
    when(dataSource.getConnection())
        .thenThrow(new SQLException("connection to jdbc:postgresql://secret-host:5432/db refused"));

    ReadinessService.Readiness readiness =
        service(dataSource, configuredClerk(), new MockEnvironment(), null).check();

    assertFalse(readiness.ready());
    assertEquals("DOWN", readiness.components().get("database"));
    assertEquals("DOWN", readiness.components().get("migrations"));
    assertFalse(readiness.components().toString().contains("secret-host"));
  }

  @Test
  void missingAuthConfigurationFailsReadiness() throws Exception {
    ReadinessService.Readiness noIssuer =
        service(
                workingDataSource(),
                clerk("", SECRET_ISSUER + "/.well-known/jwks.json", List.of("https://app.test")),
                new MockEnvironment(),
                null)
            .check();
    assertFalse(noIssuer.ready());
    assertEquals("DOWN", noIssuer.components().get("auth"));
    assertEquals("UP", noIssuer.components().get("database"));

    ReadinessService.Readiness noParties =
        service(
                workingDataSource(),
                clerk(SECRET_ISSUER, SECRET_ISSUER + "/.well-known/jwks.json", List.of()),
                new MockEnvironment(),
                null)
            .check();
    assertFalse(noParties.ready());
    assertEquals("DOWN", noParties.components().get("auth"));
  }

  @Test
  void enabledStorageMustBeConfiguredAndWritable(@TempDir Path tempDir) throws Exception {
    MockEnvironment enabledNoPath = new MockEnvironment();
    enabledNoPath.setProperty("validexia.documents.storage-enabled", "true");
    ReadinessService.Readiness unconfigured =
        service(workingDataSource(), configuredClerk(), enabledNoPath, null).check();
    assertFalse(unconfigured.ready());
    assertEquals("DOWN", unconfigured.components().get("storage"));

    MockEnvironment enabledWithPath = new MockEnvironment();
    enabledWithPath.setProperty("validexia.documents.storage-enabled", "true");
    enabledWithPath.setProperty("validexia.documents.storage-base-path", tempDir.toString());
    ReadinessService.Readiness configured =
        service(workingDataSource(), configuredClerk(), enabledWithPath, null).check();
    assertTrue(configured.ready());
    assertEquals("UP", configured.components().get("storage"));
    assertFalse(configured.components().toString().contains(tempDir.toString()));

    MockEnvironment enabledMissingDir = new MockEnvironment();
    enabledMissingDir.setProperty("validexia.documents.storage-enabled", "true");
    enabledMissingDir.setProperty(
        "validexia.documents.storage-base-path", tempDir.resolve("missing").toString());
    assertEquals(
        "DOWN",
        service(workingDataSource(), configuredClerk(), enabledMissingDir, null)
            .check()
            .components()
            .get("storage"));
  }

  @Test
  void objectStorageReadinessIsConfigurationPresenceOnly() throws Exception {
    MockEnvironment configured = new MockEnvironment();
    configured.setProperty("validexia.documents.storage-enabled", "true");
    configured.setProperty("validexia.documents.storage-adapter", "s3");
    configured.setProperty(
        "validexia.documents.object-endpoint", "https://secret-account.r2.example");
    configured.setProperty("validexia.documents.object-bucket", "secret-bucket");
    configured.setProperty("validexia.documents.object-access-key", "fixture-access");
    configured.setProperty("validexia.documents.object-secret-key", "fixture-secret");
    ReadinessService.Readiness ready =
        service(workingDataSource(), configuredClerk(), configured, null).check();
    assertEquals("UP", ready.components().get("storage"));
    assertFalse(ready.components().toString().contains("secret-account"));
    assertFalse(ready.components().toString().contains("secret-bucket"));
    assertFalse(ready.components().toString().contains("fixture-secret"));

    MockEnvironment missingCredentials = new MockEnvironment();
    missingCredentials.setProperty("validexia.documents.storage-enabled", "true");
    missingCredentials.setProperty("validexia.documents.storage-adapter", "s3");
    missingCredentials.setProperty(
        "validexia.documents.object-endpoint", "https://account.r2.example");
    assertEquals(
        "DOWN",
        service(workingDataSource(), configuredClerk(), missingCredentials, null)
            .check()
            .components()
            .get("storage"));

    MockEnvironment unknownAdapter = new MockEnvironment();
    unknownAdapter.setProperty("validexia.documents.storage-enabled", "true");
    unknownAdapter.setProperty("validexia.documents.storage-adapter", "gcs");
    assertEquals(
        "DOWN",
        service(workingDataSource(), configuredClerk(), unknownAdapter, null)
            .check()
            .components()
            .get("storage"));
  }

  @Test
  void migrationStateIsCheckedWhenFlywayBeanExists() throws Exception {
    Flyway flyway = mock(Flyway.class);
    MigrationInfoService info = mock(MigrationInfoService.class);
    MigrationInfo current = mock(MigrationInfo.class);
    MigrationInfo applied = mock(MigrationInfo.class);
    when(flyway.info()).thenReturn(info);
    when(info.current()).thenReturn(current);
    when(info.pending()).thenReturn(new MigrationInfo[0]);
    when(applied.getState()).thenReturn(MigrationState.SUCCESS);
    when(info.all()).thenReturn(new MigrationInfo[] {applied});

    ReadinessService.Readiness ok =
        service(workingDataSource(), configuredClerk(), new MockEnvironment(), flyway).check();
    assertTrue(ok.ready());
    assertEquals("UP", ok.components().get("migrations"));

    when(info.pending()).thenReturn(new MigrationInfo[] {mock(MigrationInfo.class)});
    ReadinessService.Readiness pending =
        service(workingDataSource(), configuredClerk(), new MockEnvironment(), flyway).check();
    assertFalse(pending.ready());
    assertEquals("DOWN", pending.components().get("migrations"));

    when(info.pending()).thenReturn(new MigrationInfo[0]);
    when(applied.getState()).thenReturn(MigrationState.FAILED);
    ReadinessService.Readiness failed =
        service(workingDataSource(), configuredClerk(), new MockEnvironment(), flyway).check();
    assertFalse(failed.ready());
    assertEquals("DOWN", failed.components().get("migrations"));
  }

  @Test
  void hangingDatabaseCheckIsBoundedByTimeout() throws Exception {
    DataSource dataSource = mock(DataSource.class);
    when(dataSource.getConnection())
        .thenAnswer(
            invocation -> {
              Thread.sleep(10_000);
              return mock(Connection.class);
            });
    ReadinessService service =
        new ReadinessService(
            dataSource,
            configuredClerk(),
            new MockEnvironment(),
            flywayProvider(null),
            Duration.ofMillis(300));

    long started = System.nanoTime();
    ReadinessService.Readiness readiness = service.check();
    long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();

    assertFalse(readiness.ready());
    assertEquals("DOWN", readiness.components().get("database"));
    assertTrue(elapsedMillis < 3_000, "readiness took " + elapsedMillis + "ms");
    service.shutdown();
  }
}
