package com.validexia.platform.health;

import com.validexia.platform.config.ClerkProperties;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * Readiness evaluation for {@code GET /api/v1/health/ready} (M3.36, following the M3.33 health
 * inspection).
 *
 * <p>Readiness answers "can this instance serve requests?" — database reachable, migrations applied
 * and compatible, auth configuration present, and document storage either explicitly disabled or
 * actually configured. It is deliberately separate from liveness ({@code /api/v1/health/live}),
 * which checks nothing but the process itself, so a dependency outage stops routing without
 * triggering restarts.
 *
 * <p>Safety properties: component statuses only — never configuration values, connection strings,
 * hostnames, paths, versions or exception messages. No network call is made for auth (configuration
 * presence only; the JWKS document is never fetched by a probe) and no AI provider is consulted
 * (optional dependency, live evaluation unpassed). The database and migration checks run on a small
 * bounded executor with a hard timeout so a hanging database cannot pile up probe threads or
 * connections; overload or timeout reports DOWN rather than queueing.
 */
@Service
public class ReadinessService {

  private static final Logger log = LoggerFactory.getLogger(ReadinessService.class);

  static final String UP = "UP";
  static final String DOWN = "DOWN";
  static final String DISABLED = "DISABLED";
  static final String UNKNOWN = "UNKNOWN";

  /** Hard bound for the database + migration checks combined. */
  static final Duration DEFAULT_CHECK_TIMEOUT = Duration.ofSeconds(2);

  private final DataSource dataSource;
  private final ClerkProperties clerkProperties;
  private final Environment environment;
  private final ObjectProvider<Flyway> flywayProvider;
  private final Duration checkTimeout;
  private final ExecutorService checkExecutor;

  @Autowired
  public ReadinessService(
      DataSource dataSource,
      ClerkProperties clerkProperties,
      Environment environment,
      ObjectProvider<Flyway> flywayProvider) {
    this(dataSource, clerkProperties, environment, flywayProvider, DEFAULT_CHECK_TIMEOUT);
  }

  ReadinessService(
      DataSource dataSource,
      ClerkProperties clerkProperties,
      Environment environment,
      ObjectProvider<Flyway> flywayProvider,
      Duration checkTimeout) {
    this.dataSource = dataSource;
    this.clerkProperties = clerkProperties;
    this.environment = environment;
    this.flywayProvider = flywayProvider;
    this.checkTimeout = checkTimeout;
    // Two probe threads and a queue of two: a hanging database can occupy at most these,
    // and further probes are rejected (reported DOWN) instead of piling up behind them.
    this.checkExecutor =
        new ThreadPoolExecutor(
            2,
            2,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(2),
            new ProbeThreadFactory(),
            new ThreadPoolExecutor.AbortPolicy());
  }

  /** Outcome of one readiness evaluation: overall flag plus per-component statuses. */
  public record Readiness(boolean ready, Map<String, String> components) {}

  public Readiness check() {
    Map<String, String> components = new LinkedHashMap<>();
    String[] databaseAndMigrations = checkDatabaseAndMigrations();
    components.put("database", databaseAndMigrations[0]);
    components.put("migrations", databaseAndMigrations[1]);
    components.put("auth", authStatus());
    components.put("storage", storageStatus());
    boolean ready = components.values().stream().noneMatch(DOWN::equals);
    return new Readiness(ready, Collections.unmodifiableMap(components));
  }

  /**
   * Database connectivity (cheap {@code SELECT 1} as the restricted app role) and, when a Flyway
   * bean exists, migration state. When Flyway is disabled there is no bean and the schema history
   * is not safely readable as the app role, so migrations report {@link #UNKNOWN} — visible, but
   * not a readiness failure: production-like profiles refuse to boot with Flyway disabled (M3.34),
   * and externally migrated deployments must verify schema state in their own pipeline.
   */
  private String[] checkDatabaseAndMigrations() {
    Future<String[]> future;
    try {
      future = checkExecutor.submit(this::probeDatabaseAndMigrations);
    } catch (RejectedExecutionException e) {
      log.warn("Readiness probe rejected: check executor saturated");
      return new String[] {DOWN, DOWN};
    }
    try {
      return future.get(checkTimeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      log.warn("Readiness database check timed out");
      return new String[] {DOWN, DOWN};
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      future.cancel(true);
      return new String[] {DOWN, DOWN};
    } catch (ExecutionException e) {
      // probeDatabaseAndMigrations handles its own failures; this is defensive only. The
      // exception itself is never surfaced — messages can carry hostnames or credentials.
      Throwable cause = e.getCause() == null ? e : e.getCause();
      log.warn("Readiness database check failed ({})", cause.getClass().getSimpleName());
      return new String[] {DOWN, DOWN};
    }
  }

  private String[] probeDatabaseAndMigrations() {
    try (Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement()) {
      statement.setQueryTimeout((int) Math.max(1, checkTimeout.toSeconds()));
      statement.execute("SELECT 1");
    } catch (Exception e) {
      log.warn("Readiness database probe failed ({})", e.getClass().getSimpleName());
      return new String[] {DOWN, DOWN};
    }
    return new String[] {UP, migrationsStatus()};
  }

  private String migrationsStatus() {
    Flyway flyway = flywayProvider.getIfAvailable();
    if (flyway == null) {
      return UNKNOWN;
    }
    try {
      if (flyway.info().current() == null || flyway.info().pending().length > 0) {
        return DOWN;
      }
      for (MigrationInfo info : flyway.info().all()) {
        MigrationState state = info.getState();
        // Anything other than a cleanly applied migration (failed, missing, future,
        // outdated checksum, out-of-order, ...) means the schema and this build disagree.
        if (state != MigrationState.SUCCESS && state != MigrationState.BASELINE) {
          return DOWN;
        }
      }
      return UP;
    } catch (Exception e) {
      log.warn("Readiness migration probe failed ({})", e.getClass().getSimpleName());
      return DOWN;
    }
  }

  /**
   * Auth configuration presence only — issuer, JWKS URL and authorized parties must all be set or
   * every protected request fails closed while the process looks healthy (the M3.33 finding). No
   * JWKS fetch: a probe must not depend on, or hammer, the identity provider. Values are never
   * returned.
   */
  private String authStatus() {
    boolean configured =
        isPresent(clerkProperties.issuer())
            && isPresent(clerkProperties.jwksUrl())
            && !clerkProperties.authorizedParties().isEmpty();
    return configured ? UP : DOWN;
  }

  /**
   * Document storage follows the M3.34 rule: explicitly disabled storage is a legitimate
   * configuration (uploads reject with an explicit error; metadata stays readable) and does not
   * fail readiness. Enabled local storage must have a configured, existing, writable root; enabled
   * object storage (M3.41) must have its endpoint/bucket/credentials configured —
   * enabled-but-unconfigured is exactly the silent-degradation case readiness exists to catch. The
   * path itself is never returned.
   */
  private String storageStatus() {
    boolean enabled =
        environment.getProperty("validexia.documents.storage-enabled", Boolean.class, false);
    if (!enabled) {
      return DISABLED;
    }
    String adapter = environment.getProperty("validexia.documents.storage-adapter", "");
    if ("s3".equalsIgnoreCase(adapter.trim())) {
      // M3.41: configuration presence only — a probe never calls the storage provider, and
      // endpoint/bucket/credential values are never returned.
      boolean configured =
          isPresent(environment.getProperty("validexia.documents.object-endpoint"))
              && isPresent(environment.getProperty("validexia.documents.object-bucket"))
              && isPresent(environment.getProperty("validexia.documents.object-access-key"))
              && isPresent(environment.getProperty("validexia.documents.object-secret-key"));
      return configured ? UP : DOWN;
    }
    if (!adapter.isBlank() && !"local".equalsIgnoreCase(adapter.trim())) {
      return DOWN;
    }
    String basePath = environment.getProperty("validexia.documents.storage-base-path");
    if (!isPresent(basePath)) {
      return DOWN;
    }
    try {
      Path root = Path.of(basePath);
      return Files.isDirectory(root) && Files.isWritable(root) ? UP : DOWN;
    } catch (Exception e) {
      return DOWN;
    }
  }

  private static boolean isPresent(@Nullable String value) {
    return value != null && !value.isBlank();
  }

  @PreDestroy
  void shutdown() {
    checkExecutor.shutdownNow();
  }

  private static final class ProbeThreadFactory implements ThreadFactory {
    private final AtomicInteger sequence = new AtomicInteger();

    @Override
    public Thread newThread(Runnable runnable) {
      Thread thread =
          new Thread(runnable, "validexia-readiness-probe-" + sequence.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    }
  }
}
