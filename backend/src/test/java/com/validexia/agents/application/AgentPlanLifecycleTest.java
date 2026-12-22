package com.validexia.agents.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.agents.domain.RiskClass;
import com.validexia.agents.domain.RunMode;
import com.validexia.agents.infrastructure.AgentsRepository;
import com.validexia.agents.infrastructure.AgentsRepository.AgentRunRow;
import com.validexia.agents.infrastructure.AgentsRepository.AgentTaskRow;
import com.validexia.agents.infrastructure.AgentsRepository.ClaimOutcome;
import com.validexia.agents.infrastructure.AgentsRepository.PlanTask;
import com.validexia.audit.AuditService;
import com.validexia.platform.tenancy.TenantContext;
import com.validexia.support.TestClerkConfig;
import com.validexia.support.TestDatabase;
import java.sql.Connection;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Plan-initialization lifecycle (migration V8): a run and its plan commit atomically, plan
 * readiness is explicit state, and no caller can execute or settle a partially initialized run.
 * Regression suite for the duplicate-creator race found in PR #3 review: a second creator with the
 * same idempotency key could reach execution before the winner persisted the plan and mark the
 * still-empty run SUCCEEDED. All interleavings are driven by latches, never sleeps.
 */
@SpringBootTest(
    properties = {
      "validexia.clerk.issuer=https://clerk.test.example",
      "validexia.clerk.jwks-url=https://clerk.test.example/.well-known/jwks.json",
      "validexia.clerk.authorized-parties=https://app.validexia.test"
    })
@Import(TestClerkConfig.class)
class AgentPlanLifecycleTest {

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    TestDatabase.springProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @Autowired AgentsRepository repository;
  @Autowired AuditService audit;
  @Autowired javax.sql.DataSource dataSource;

  private final JdbcTemplate admin = TestDatabase.adminJdbc();

  // -- Test doubles ---------------------------------------------------------------

  /** A READ tool that counts its invocations. */
  static final class CountingTool implements ToolHandler {
    final AtomicInteger entries = new AtomicInteger();

    @Override
    public String key() {
      return "test.count";
    }

    @Override
    public RiskClass riskClass() {
      return RiskClass.READ;
    }

    @Override
    public String execute(String inputJson) {
      entries.incrementAndGet();
      return "{}";
    }
  }

  /** A tool that blocks until interrupted, recording that the interrupt arrived. */
  static final class InterruptibleTool implements ToolHandler {
    final CountDownLatch interrupted = new CountDownLatch(1);

    @Override
    public String key() {
      return "test.hanging";
    }

    @Override
    public RiskClass riskClass() {
      return RiskClass.READ;
    }

    @Override
    public String execute(String inputJson) {
      try {
        if (!new CountDownLatch(1).await(60, TimeUnit.SECONDS)) {
          throw new IllegalStateException("latch unexpectedly released");
        }
      } catch (InterruptedException e) {
        interrupted.countDown();
        Thread.currentThread().interrupt();
        throw new RuntimeException("interrupted", e);
      }
      return "{}";
    }
  }

  /** A tool that deliberately swallows interrupts and keeps running until released. */
  static final class IgnoringTool implements ToolHandler {
    final AtomicInteger entries = new AtomicInteger();
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch interruptIgnored = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);

    @Override
    public String key() {
      return "test.ignoring";
    }

    @Override
    public RiskClass riskClass() {
      return RiskClass.READ;
    }

    @Override
    public String execute(String inputJson) {
      entries.incrementAndGet();
      entered.countDown();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (release.getCount() > 0 && System.nanoTime() < deadline) {
        try {
          release.await(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
          // Deliberately swallowed: this tool ignores interruption and keeps running.
          interruptIgnored.countDown();
        }
      }
      return "{\"done\":true}";
    }
  }

  /** A tool that blocks until the test releases it. */
  static final class LatchTool implements ToolHandler {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);

    @Override
    public String key() {
      return "test.latch";
    }

    @Override
    public RiskClass riskClass() {
      return RiskClass.READ;
    }

    @Override
    public String execute(String inputJson) {
      entered.countDown();
      try {
        if (!release.await(30, TimeUnit.SECONDS)) {
          throw new IllegalStateException("test latch was never released");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new RuntimeException(e);
      }
      return "{}";
    }
  }

  private static AgentPlanner immediatePlanner(
      String agentKey, List<AgentPlanner.PlannedTask> plan) {
    return new AgentPlanner() {
      @Override
      public String agentKey() {
        return agentKey;
      }

      @Override
      public List<AgentPlanner.PlannedTask> plan(String objective, String contextJson) {
        return plan;
      }
    };
  }

  /** A planner that pauses mid-plan until the test releases it. */
  static final class PausingPlanner implements AgentPlanner {
    final CountDownLatch planEntered = new CountDownLatch(1);
    final CountDownLatch releasePlan = new CountDownLatch(1);
    private final String agentKey;

    PausingPlanner(String agentKey) {
      this.agentKey = agentKey;
    }

    @Override
    public String agentKey() {
      return agentKey;
    }

    @Override
    public List<AgentPlanner.PlannedTask> plan(String objective, String contextJson) {
      planEntered.countDown();
      try {
        if (!releasePlan.await(20, TimeUnit.SECONDS)) {
          throw new IllegalStateException("test latch was never released");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new RuntimeException(e);
      }
      return List.of(new AgentPlanner.PlannedTask("test.count", "{}"));
    }
  }

  /** A planner that fails its first call and plans normally afterwards. */
  static final class FlakyPlanner implements AgentPlanner {
    final AtomicBoolean failNext = new AtomicBoolean(true);
    private final String agentKey;

    FlakyPlanner(String agentKey) {
      this.agentKey = agentKey;
    }

    @Override
    public String agentKey() {
      return agentKey;
    }

    @Override
    public List<AgentPlanner.PlannedTask> plan(String objective, String contextJson) {
      if (failNext.getAndSet(false)) {
        throw new IllegalStateException("planner unavailable");
      }
      return List.of(new AgentPlanner.PlannedTask("test.count", "{}"));
    }
  }

  // -- Helpers ----------------------------------------------------------------------

  private AgentEngine engineFor(AgentPlanner planner, ToolHandler tool) {
    return engineFor(planner, List.of(tool));
  }

  private AgentEngine engineFor(AgentPlanner planner, List<ToolHandler> tools) {
    return new AgentEngine(
        repository, new AgentRegistry(List.of(planner)), new ToolRegistry(tools), audit);
  }

  /** Creates a bare tenant and user; returns [tenantId, userId]. */
  private UUID[] tenantAndUser() {
    UUID tenantId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.tenants (id, name, slug) VALUES (?, 'PlanLifecycle', ?)",
        tenantId,
        "p-" + tenantId);
    admin.update(
        "INSERT INTO public.users (id, external_subject) VALUES (?, ?)", userId, "sub-" + userId);
    return new UUID[] {tenantId, userId};
  }

  private void register(UUID tenantId, UUID userId, String agentKey) {
    repository.registerDefinition(
        tenantId, userId, agentKey, "Test agent", "", "DETERMINISTIC", "{}");
  }

  private int auditCount(UUID tenantId, String action, UUID entityId) {
    return admin.queryForObject(
        "SELECT count(*) FROM public.audit_events WHERE tenant_key = ? AND action = ?"
            + " AND entity_id = ?",
        Integer.class,
        tenantId.toString(),
        action,
        entityId.toString());
  }

  private int runCountByKey(UUID tenantId, String key) {
    return admin
        .queryForObject(
            "SELECT count(*) FROM public.agent_runs WHERE tenant_id = ? AND idempotency_key = ?",
            Integer.class,
            tenantId,
            key)
        .intValue();
  }

  // -- Tests ------------------------------------------------------------------------

  /**
   * The PR #3 review race, replayed against the fixed lifecycle. Creator A is paused before its
   * plan is persisted; creator B arrives with the same idempotency key. Under the old code B
   * received A's half-created run, saw an empty task list, and marked it SUCCEEDED. Now nothing of
   * A's run exists until the plan commits atomically: B creates and completes the whole run itself,
   * and A converges on the finished run without re-executing anything.
   */
  @Test
  void duplicateCreatorCannotSettleOrExecuteAnUnreadyPlan() throws Exception {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.planrace");
    CountingTool tool = new CountingTool();
    PausingPlanner pausing = new PausingPlanner("test.planrace");
    AgentEngine engineA = engineFor(pausing, tool);
    AgentEngine engineB =
        engineFor(
            immediatePlanner(
                "test.planrace", List.of(new AgentPlanner.PlannedTask("test.count", "{}"))),
            tool);

    ExecutorService pool = Executors.newFixedThreadPool(1);
    try {
      Future<AgentData.Run> creatorA =
          pool.submit(
              () ->
                  engineA.createAndStart(
                      tenantId,
                      userId,
                      "test.planrace",
                      "obj",
                      RunMode.AUTONOMOUS,
                      "race-key",
                      "{}"));
      assertTrue(pausing.planEntered.await(15, TimeUnit.SECONDS), "creator A reached its plan");

      // A is paused before persistence: no run is visible to anyone, so there is no
      // half-initialized run for B to settle or execute.
      assertTrue(repository.listRuns(tenantId, userId).isEmpty(), "no run may be visible yet");
      assertEquals(0, runCountByKey(tenantId, "race-key"));

      // B, same key: creates the run WITH its complete plan in one commit and executes it.
      AgentData.Run byB =
          engineB.createAndStart(
              tenantId, userId, "test.planrace", "obj", RunMode.AUTONOMOUS, "race-key", "{}");
      assertEquals("SUCCEEDED", byB.state());
      assertEquals(1, tool.entries.get());

      // A resumes and converges on the same finished run.
      pausing.releasePlan.countDown();
      AgentData.Run byA = creatorA.get(15, TimeUnit.SECONDS);
      assertEquals(byB.id(), byA.id());
      assertEquals("SUCCEEDED", byA.state());

      // The plan was persisted exactly once, and the tool executed exactly once.
      assertEquals(1, runCountByKey(tenantId, "race-key"));
      assertEquals(1, repository.listTasks(tenantId, userId, byB.id()).size());
      assertEquals(1, tool.entries.get());
      assertEquals(1, auditCount(tenantId, "AGENT_RUN_CREATED", byB.id()));
      UUID taskId = repository.listTasks(tenantId, userId, byB.id()).get(0).id();
      assertEquals(1, auditCount(tenantId, "AGENT_TASK_EXECUTED", taskId));
      assertEquals(1, auditCount(tenantId, "AGENT_RUN_SUCCEEDED", byB.id()));
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * Defence in depth behind the atomic creation path: a run whose plan is not marked ready (only
   * reachable via the legacy split creation functions) can never be executed or settled — an empty
   * task list means "not initialized", never "done".
   */
  @Test
  void anUnreadyRunIsNeverExecutedOrSettled() {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.unready");
    CountingTool tool = new CountingTool();
    AgentEngine engine =
        engineFor(
            immediatePlanner(
                "test.unready", List.of(new AgentPlanner.PlannedTask("test.count", "{}"))),
            tool);

    UUID runId =
        repository
            .createRun(tenantId, userId, "test.unready", "obj", "AUTONOMOUS", null, "{}")
            .runId();
    // Even with a task attached, an unready run does not execute.
    repository.addTask(tenantId, userId, runId, 1, "test.count", "READ", "{}", runId + ":1");

    AgentData.Run result = engine.execute(tenantId, userId, runId);
    assertEquals("PENDING", result.state());
    assertEquals(0, tool.entries.get());
    assertEquals(0, auditCount(tenantId, "AGENT_RUN_SUCCEEDED", runId));
  }

  /** A planner failure happens before any persistence: no run, no tasks, and a clean retry. */
  @Test
  void plannerFailureLeavesNoRunBehind() {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.flaky");
    CountingTool tool = new CountingTool();
    AgentEngine engine = engineFor(new FlakyPlanner("test.flaky"), tool);

    assertThrows(
        IllegalStateException.class,
        () ->
            engine.createAndStart(
                tenantId, userId, "test.flaky", "obj", RunMode.AUTONOMOUS, "fail-key", "{}"));
    assertEquals(0, runCountByKey(tenantId, "fail-key"));
    assertTrue(repository.listRuns(tenantId, userId).isEmpty());

    AgentData.Run retried =
        engine.createAndStart(
            tenantId, userId, "test.flaky", "obj", RunMode.AUTONOMOUS, "fail-key", "{}");
    assertEquals("SUCCEEDED", retried.state());
    assertEquals(1, runCountByKey(tenantId, "fail-key"));
    assertEquals(1, repository.listTasks(tenantId, userId, retried.id()).size());
    assertEquals(1, tool.entries.get());
  }

  /** A legitimately empty plan is valid: explicitly plan-ready, zero tasks, settles at once. */
  @Test
  void aLegitimatelyEmptyPlanIsReadyAndSucceeds() {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.empty");
    CountingTool tool = new CountingTool();
    AgentEngine engine = engineFor(immediatePlanner("test.empty", List.of()), tool);

    AgentData.Run run =
        engine.createAndStart(
            tenantId, userId, "test.empty", "obj", RunMode.AUTONOMOUS, "empty-key", "{}");
    assertEquals("SUCCEEDED", run.state());
    assertTrue(repository.listTasks(tenantId, userId, run.id()).isEmpty());
    assertTrue(
        repository.getRun(tenantId, userId, run.id()).orElseThrow().planReady(),
        "an empty plan must still be explicitly plan-ready");
    assertEquals(0, tool.entries.get());
    assertEquals(1, auditCount(tenantId, "AGENT_RUN_CREATED", run.id()));
    assertEquals(1, auditCount(tenantId, "AGENT_RUN_SUCCEEDED", run.id()));
  }

  /** The database validates lease durations: positive and bounded (migration V8). */
  @Test
  void claimRejectsOutOfRangeLeaseDurations() {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.leasebounds");
    UUID runId =
        repository
            .createRunWithPlan(
                tenantId,
                userId,
                "test.leasebounds",
                "obj",
                "AUTONOMOUS",
                null,
                "{}",
                List.of(new PlanTask("test.count", "READ", "{}")))
            .runId();
    AgentTaskRow task = repository.listTasks(tenantId, userId, runId).get(0);

    assertThrows(
        DataAccessException.class,
        () -> repository.claimTask(tenantId, userId, runId, task.id(), "exec", 0));
    assertThrows(
        DataAccessException.class,
        () -> repository.claimTask(tenantId, userId, runId, task.id(), "exec", 3601));
    // A valid duration still claims normally.
    assertTrue(repository.claimTask(tenantId, userId, runId, task.id(), "exec", 30).claimed());
  }

  /**
   * The execution budget is a request, not a kill: a tool that RESPONDS to interruption ends, and
   * only then is its task failed — the recorded outcome belongs to an invocation that has actually
   * ended, settled by the claim owner while its (heartbeat-held) claim is valid.
   */
  @Test
  void toolTimeoutFailsTheTaskWithinTheLease() throws Exception {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.timeout");
    InterruptibleTool tool = new InterruptibleTool();
    AgentEngine engine =
        new AgentEngine(
            repository,
            new AgentRegistry(
                List.of(
                    immediatePlanner(
                        "test.timeout",
                        List.of(new AgentPlanner.PlannedTask("test.hanging", "{}"))))),
            new ToolRegistry(List.of(tool)),
            audit,
            3,
            1,
            4,
            16);

    long startedNanos = System.nanoTime();
    AgentData.Run run =
        engine.createAndStart(
            tenantId, userId, "test.timeout", "obj", RunMode.AUTONOMOUS, "timeout-key", "{}");
    long elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedNanos);

    assertEquals("FAILED", run.state());
    assertTrue(elapsedSeconds < 15, "timeout must fire promptly, took " + elapsedSeconds + "s");
    AgentTaskRow task = repository.listTasks(tenantId, userId, run.id()).get(0);
    assertEquals("FAILED", task.state());
    assertTrue(
        task.error() != null && task.error().contains("timed out"),
        "task error must name the timeout, got: " + task.error());
    assertTrue(tool.interrupted.await(5, TimeUnit.SECONDS), "the tool thread was interrupted");
    assertEquals(1, auditCount(tenantId, "AGENT_RUN_FAILED", run.id()));
  }

  /**
   * Finding 7: a tool that IGNORES interruption keeps running past the execution budget and past
   * the point where its lease would have expired. The heartbeat holds its claim, so no takeover can
   * start a second invocation; the task stays honestly RUNNING; and when the tool finally ends, its
   * real outcome is recorded exactly once.
   */
  @Test
  void aToolThatIgnoresInterruptionIsNeverInvokedTwice() throws Exception {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.ignoring");
    IgnoringTool tool = new IgnoringTool();
    AgentEngine engine =
        new AgentEngine(
            repository,
            new AgentRegistry(
                List.of(
                    immediatePlanner(
                        "test.ignoring",
                        List.of(new AgentPlanner.PlannedTask("test.ignoring", "{}"))))),
            new ToolRegistry(List.of(tool)),
            audit,
            3,
            1,
            4,
            16);

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<AgentData.Run> owner =
          pool.submit(
              () ->
                  engine.createAndStart(
                      tenantId,
                      userId,
                      "test.ignoring",
                      "obj",
                      RunMode.AUTONOMOUS,
                      "ignore-key",
                      "{}"));
      assertTrue(tool.entered.await(15, TimeUnit.SECONDS), "the tool started");
      assertTrue(
          tool.interruptIgnored.await(15, TimeUnit.SECONDS),
          "the budget fired, interruption was requested — and ignored");
      UUID runId = repository.listRuns(tenantId, userId).get(0).id();

      // Let more than a full lease duration pass with the tool still running. Without the
      // heartbeat the claim would now be expired and takeable.
      Thread.sleep(5000);
      AgentTaskRow during = repository.listTasks(tenantId, userId, runId).get(0);
      assertEquals("RUNNING", during.state());

      // A second executor observes the live claim and cannot invoke the tool again.
      AgentData.Run second =
          pool.submit(() -> engine.execute(tenantId, userId, runId)).get(15, TimeUnit.SECONDS);
      assertEquals("RUNNING", second.state());
      assertEquals(1, tool.entries.get());

      // When the tool finally ends, its real outcome is recorded — exactly once.
      tool.release.countDown();
      AgentData.Run finished = owner.get(15, TimeUnit.SECONDS);
      assertEquals("SUCCEEDED", finished.state());
      assertEquals(1, tool.entries.get());
      UUID taskId = repository.listTasks(tenantId, userId, runId).get(0).id();
      assertEquals(1, auditCount(tenantId, "AGENT_TASK_EXECUTED", taskId));
      assertEquals(1, auditCount(tenantId, "AGENT_RUN_SUCCEEDED", runId));
    } finally {
      pool.shutdownNow();
    }
  }

  /** Renewal is fenced exactly like completion: executor id + attempt, and no resurrection. */
  @Test
  void renewalIsFencedByExecutorAndAttempt() {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.renew");
    UUID runId =
        repository
            .createRunWithPlan(
                tenantId,
                userId,
                "test.renew",
                "obj",
                "AUTONOMOUS",
                null,
                "{}",
                List.of(new PlanTask("test.count", "READ", "{}")))
            .runId();
    AgentTaskRow task = repository.listTasks(tenantId, userId, runId).get(0);

    ClaimOutcome claim = repository.claimTask(tenantId, userId, runId, task.id(), "exec-1", 30);
    assertTrue(claim.claimed());
    // Neither a different executor nor a different attempt can renew this claim.
    assertFalse(
        repository.renewTaskClaim(tenantId, userId, task.id(), "exec-2", claim.attempt(), 30));
    assertFalse(
        repository.renewTaskClaim(tenantId, userId, task.id(), "exec-1", claim.attempt() + 1, 30));
    // The owner renews.
    assertTrue(
        repository.renewTaskClaim(tenantId, userId, task.id(), "exec-1", claim.attempt(), 30));

    // An expired claim cannot be resurrected by its old owner.
    admin.update(
        "UPDATE public.agent_tasks SET claim_expires_at = now() - interval '1 minute'"
            + " WHERE id = ?",
        task.id());
    assertFalse(
        repository.renewTaskClaim(tenantId, userId, task.id(), "exec-1", claim.attempt(), 30));

    // After a takeover the fence has moved: the stale owner stays locked out.
    ClaimOutcome takeover = repository.claimTask(tenantId, userId, runId, task.id(), "exec-2", 30);
    assertTrue(takeover.claimed());
    assertFalse(
        repository.renewTaskClaim(tenantId, userId, task.id(), "exec-1", claim.attempt(), 30));
    assertTrue(
        repository.renewTaskClaim(tenantId, userId, task.id(), "exec-2", takeover.attempt(), 30));
  }

  /**
   * When the database is unavailable during renewal, the heartbeat treats the failure as transient:
   * it keeps retrying and never declares the claim lost on the basis of an error.
   */
  @Test
  void heartbeatTreatsRenewerFailuresAsTransient() throws Exception {
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      AtomicInteger calls = new AtomicInteger();
      CountDownLatch fourthCall = new CountDownLatch(1);
      TaskClaimHeartbeat.Renewer renewer =
          () -> {
            int call = calls.incrementAndGet();
            if (call >= 4) {
              fourthCall.countDown();
            }
            if (call <= 3) {
              throw new RuntimeException("database unavailable");
            }
            return true;
          };
      try (TaskClaimHeartbeat heartbeat = TaskClaimHeartbeat.start(scheduler, renewer, 1)) {
        assertTrue(
            fourthCall.await(15, TimeUnit.SECONDS), "the heartbeat kept retrying after failures");
        assertFalse(heartbeat.claimLost());
      }
    } finally {
      scheduler.shutdownNow();
    }
  }

  /** Only an explicit fenced-out renewal (a false) signals claim loss. */
  @Test
  void heartbeatSignalsProvenClaimLoss() throws Exception {
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      CountDownLatch called = new CountDownLatch(1);
      TaskClaimHeartbeat.Renewer renewer =
          () -> {
            called.countDown();
            return false;
          };
      try (TaskClaimHeartbeat heartbeat = TaskClaimHeartbeat.start(scheduler, renewer, 1)) {
        assertTrue(called.await(15, TimeUnit.SECONDS));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!heartbeat.claimLost() && System.nanoTime() < deadline) {
          Thread.sleep(25);
        }
        assertTrue(heartbeat.claimLost(), "a fenced-out renewal must signal claim loss");
      }
    } finally {
      scheduler.shutdownNow();
    }
  }

  /**
   * Bounded execution capacity: with the single tool thread busy and no queue, a second invocation
   * is rejected BEFORE it starts — its task fails with the capacity error and its tool is never
   * invoked. (Failing a task is only safe here because nothing ran.)
   */
  @Test
  void saturatedToolCapacityRejectsWithoutStartingTheInvocation() throws Exception {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.sat-block");
    register(tenantId, userId, "test.sat-count");
    LatchTool blocking = new LatchTool();
    CountingTool counting = new CountingTool();
    AgentEngine engine =
        new AgentEngine(
            repository,
            new AgentRegistry(
                List.of(
                    immediatePlanner(
                        "test.sat-block",
                        List.of(new AgentPlanner.PlannedTask("test.latch", "{}"))),
                    immediatePlanner(
                        "test.sat-count",
                        List.of(new AgentPlanner.PlannedTask("test.count", "{}"))))),
            new ToolRegistry(List.of(blocking, counting)),
            audit,
            30,
            20,
            1,
            0);

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<AgentData.Run> first =
          pool.submit(
              () ->
                  engine.createAndStart(
                      tenantId,
                      userId,
                      "test.sat-block",
                      "obj",
                      RunMode.AUTONOMOUS,
                      "sat-key-1",
                      "{}"));
      assertTrue(blocking.entered.await(15, TimeUnit.SECONDS), "the only tool thread is busy");

      AgentData.Run rejected =
          pool.submit(
                  () ->
                      engine.createAndStart(
                          tenantId,
                          userId,
                          "test.sat-count",
                          "obj",
                          RunMode.AUTONOMOUS,
                          "sat-key-2",
                          "{}"))
              .get(15, TimeUnit.SECONDS);
      assertEquals("FAILED", rejected.state());
      assertEquals(0, counting.entries.get());
      AgentTaskRow rejectedTask = repository.listTasks(tenantId, userId, rejected.id()).get(0);
      assertEquals("FAILED", rejectedTask.state());
      assertTrue(
          rejectedTask.error() != null && rejectedTask.error().contains("capacity"),
          "the rejection must name the capacity limit, got: " + rejectedTask.error());

      blocking.release.countDown();
      assertEquals("SUCCEEDED", first.get(15, TimeUnit.SECONDS).state());
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * Finding 8: interrupting the ENGINE thread must not abandon the invocation. The old handler
   * restored the flag and threw at once, closing the heartbeat while the tool kept running — its
   * claim could then expire and a takeover could invoke the same task concurrently. Now the engine
   * requests the tool's interruption, keeps observing with the heartbeat alive, and restores the
   * caller's interrupt status only after the invocation has actually ended.
   */
  @Test
  void callerInterruptionKeepsTheHeartbeatAndRestoresTheFlag() throws Exception {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.caller-interrupt");
    IgnoringTool tool = new IgnoringTool();
    AgentEngine engine =
        new AgentEngine(
            repository,
            new AgentRegistry(
                List.of(
                    immediatePlanner(
                        "test.caller-interrupt",
                        List.of(new AgentPlanner.PlannedTask("test.ignoring", "{}"))))),
            new ToolRegistry(List.of(tool)),
            audit,
            6,
            3,
            4,
            16);

    AtomicReference<AgentData.Run> result = new AtomicReference<>();
    AtomicBoolean restored = new AtomicBoolean();
    CountDownLatch done = new CountDownLatch(1);
    Thread engineThread =
        new Thread(
            () -> {
              try {
                result.set(
                    engine.createAndStart(
                        tenantId,
                        userId,
                        "test.caller-interrupt",
                        "obj",
                        RunMode.AUTONOMOUS,
                        "caller-key",
                        "{}"));
              } finally {
                restored.set(Thread.currentThread().isInterrupted());
                done.countDown();
              }
            });
    engineThread.start();
    assertTrue(tool.entered.await(15, TimeUnit.SECONDS), "the tool started");
    engineThread.interrupt();
    assertTrue(
        tool.interruptIgnored.await(15, TimeUnit.SECONDS),
        "the engine requested the tool's interruption — and the tool ignored it");

    // Beyond a full lease duration, the engine thread must STILL be observing (heartbeat
    // alive), the task still RUNNING, and no second executor able to invoke the tool.
    Thread.sleep(7000);
    assertEquals(1L, done.getCount(), "the engine thread must not abandon a running invocation");
    UUID runId = repository.listRuns(tenantId, userId).get(0).id();
    assertEquals("RUNNING", repository.listTasks(tenantId, userId, runId).get(0).state());
    AgentData.Run second = engine.execute(tenantId, userId, runId);
    assertEquals("RUNNING", second.state());
    assertEquals(1, tool.entries.get());

    tool.release.countDown();
    assertTrue(done.await(15, TimeUnit.SECONDS));
    // The invocation's real outcome was recorded exactly once. The run itself is still RUNNING:
    // restoring the caller's interrupt status makes the engine stop its walk after the current
    // task (its designed response to an interrupt) — a later execute() settles the run.
    assertEquals("RUNNING", result.get().state());
    assertTrue(restored.get(), "the caller's interrupt status is restored after the invocation");
    assertEquals(1, tool.entries.get());
    UUID taskId = repository.listTasks(tenantId, userId, runId).get(0).id();
    assertEquals("SUCCEEDED", repository.listTasks(tenantId, userId, runId).get(0).state());
    assertEquals(1, auditCount(tenantId, "AGENT_TASK_EXECUTED", taskId));
    AgentData.Run settled = engine.execute(tenantId, userId, runId);
    assertEquals("SUCCEEDED", settled.state());
    assertEquals(1, auditCount(tenantId, "AGENT_RUN_SUCCEEDED", runId));
    assertEquals(1, tool.entries.get());
  }

  /** An engine with one tool thread: the first run occupies it, the second invocation queues. */
  private AgentEngine queuedEngine(
      IgnoringTool blocking, CountingTool counting, int leaseSeconds, int budgetSeconds) {
    return new AgentEngine(
        repository,
        new AgentRegistry(
            List.of(
                immediatePlanner(
                    "test.q-block", List.of(new AgentPlanner.PlannedTask("test.ignoring", "{}"))),
                immediatePlanner(
                    "test.q-count", List.of(new AgentPlanner.PlannedTask("test.count", "{}"))))),
        new ToolRegistry(List.of(blocking, counting)),
        audit,
        leaseSeconds,
        budgetSeconds,
        1,
        4);
  }

  /** Polls until the given run's only task is claimed (RUNNING) or the deadline passes. */
  private void awaitTaskRunning(UUID tenantId, UUID userId, UUID runId) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (System.nanoTime() < deadline) {
      List<AgentTaskRow> tasks = repository.listTasks(tenantId, userId, runId);
      if (!tasks.isEmpty() && "RUNNING".equals(tasks.get(0).state())) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("task of run " + runId + " never became RUNNING");
  }

  /** Polls until a run for the agent key exists (its creator thread commits it asynchronously). */
  private UUID runIdOf(UUID tenantId, UUID userId, String agentKey) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (System.nanoTime() < deadline) {
      var runs = repository.listRuns(tenantId, userId);
      for (AgentRunRow run : runs) {
        if (agentKey.equals(run.agentKey())) {
          return run.id();
        }
      }
      Thread.sleep(50);
    }
    throw new AssertionError("no run for " + agentKey);
  }

  /**
   * Finding 10 (replacing the Finding 9 queued-claim scenario, which the redesign makes
   * impossible): a queued assignment holds NO claim. While the only supervisor is busy, the second
   * run's task stays PENDING — there is no lease to lose and no heartbeat to feed. When a
   * supervisor picks it up, it claims fresh and invokes the tool exactly once.
   */
  @Test
  void queuedAssignmentsHoldNoClaimAndExecuteOnceWhenPickedUp() throws Exception {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.q-block");
    register(tenantId, userId, "test.q-count");
    IgnoringTool blocking = new IgnoringTool();
    CountingTool counting = new CountingTool();
    AgentEngine engine = queuedEngine(blocking, counting, 30, 25);

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<AgentData.Run> first =
          pool.submit(
              () ->
                  engine.createAndStart(
                      tenantId,
                      userId,
                      "test.q-block",
                      "obj",
                      RunMode.AUTONOMOUS,
                      "q-key-1",
                      "{}"));
      assertTrue(blocking.entered.await(15, TimeUnit.SECONDS), "the only tool thread is busy");

      Future<AgentData.Run> second =
          pool.submit(
              () ->
                  engine.createAndStart(
                      tenantId,
                      userId,
                      "test.q-count",
                      "obj",
                      RunMode.AUTONOMOUS,
                      "q-key-2",
                      "{}"));
      UUID run2Id = runIdOf(tenantId, userId, "test.q-count");

      // For a full window the queued task must remain PENDING — never claimed, never RUNNING.
      long windowEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
      while (System.nanoTime() < windowEnd) {
        assertEquals(
            "PENDING",
            repository.listTasks(tenantId, userId, run2Id).get(0).state(),
            "a queued assignment must hold no claim");
        Thread.sleep(100);
      }

      blocking.release.countDown();
      assertEquals("SUCCEEDED", first.get(15, TimeUnit.SECONDS).state());
      assertEquals("SUCCEEDED", second.get(15, TimeUnit.SECONDS).state());
      assertEquals(
          1, counting.entries.get(), "picked up later, the task is claimed fresh and runs once");
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * Interrupting the engine thread while its assignment is QUEUED does not cancel the assignment
   * (Finding 8's philosophy, one stage earlier): the supervisor still claims and executes it
   * exactly once when a thread frees up; the engine thread observes the outcome, and its interrupt
   * status is restored afterwards, stopping its walk.
   */
  @Test
  void interruptionWhileQueuedDoesNotCancelTheAssignment() throws Exception {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.q-block");
    register(tenantId, userId, "test.q-count");
    IgnoringTool blocking = new IgnoringTool();
    CountingTool counting = new CountingTool();
    // Long lease: no renewal traffic interferes with the interrupt-status assertion.
    AgentEngine engine = queuedEngine(blocking, counting, 30, 25);

    ExecutorService pool = Executors.newFixedThreadPool(1);
    try {
      Future<AgentData.Run> first =
          pool.submit(
              () ->
                  engine.createAndStart(
                      tenantId,
                      userId,
                      "test.q-block",
                      "obj",
                      RunMode.AUTONOMOUS,
                      "q-key-1",
                      "{}"));
      assertTrue(blocking.entered.await(15, TimeUnit.SECONDS), "the only tool thread is busy");

      AtomicReference<AgentData.Run> result = new AtomicReference<>();
      AtomicBoolean restored = new AtomicBoolean();
      CountDownLatch done = new CountDownLatch(1);
      Thread secondThread =
          new Thread(
              () -> {
                try {
                  result.set(
                      engine.createAndStart(
                          tenantId,
                          userId,
                          "test.q-count",
                          "obj",
                          RunMode.AUTONOMOUS,
                          "q-key-2",
                          "{}"));
                } finally {
                  restored.set(Thread.currentThread().isInterrupted());
                  done.countDown();
                }
              });
      secondThread.start();
      UUID run2Id = runIdOf(tenantId, userId, "test.q-count");
      Thread.sleep(500); // the assignment is queued, holding no claim
      secondThread.interrupt();
      Thread.sleep(500); // absorbed: the engine thread keeps waiting for the supervisor

      blocking.release.countDown();
      assertTrue(done.await(15, TimeUnit.SECONDS));
      assertEquals("SUCCEEDED", first.get(15, TimeUnit.SECONDS).state());
      assertEquals(1, counting.entries.get(), "the queued assignment still executes exactly once");
      assertEquals("SUCCEEDED", repository.listTasks(tenantId, userId, run2Id).get(0).state());
      assertTrue(restored.get(), "the caller's interrupt status is restored afterwards");
      // The restored interrupt stopped the walk before settlement; a later execute settles it.
      assertEquals("RUNNING", result.get().state());
      assertEquals("SUCCEEDED", engine.execute(tenantId, userId, run2Id).state());
    } finally {
      pool.shutdownNow();
    }
  }

  /** ToolRun unit: cancellation requested before start — the tool is never invoked. */
  @Test
  void toolRunCancelledBeforeStartNeverExecutes() {
    CountingTool tool = new CountingTool();
    ToolRun run =
        new ToolRun(
            tool,
            new ToolInvocation(UUID.randomUUID(), UUID.randomUUID(), "run:1", 1),
            "{}",
            UUID.randomUUID(),
            UUID.randomUUID());
    run.requestInterrupt();
    assertThrows(ToolRun.NotStartedException.class, run::call);
    assertEquals(0, tool.entries.get());
  }

  /** ToolRun unit: once started, the interruption reaches the actual runner thread. */
  @Test
  void toolRunInterruptReachesTheActualRunner() throws Exception {
    LatchTool tool = new LatchTool();
    ToolRun run =
        new ToolRun(
            tool,
            new ToolInvocation(UUID.randomUUID(), UUID.randomUUID(), "run:1", 1),
            "{}",
            UUID.randomUUID(),
            UUID.randomUUID());
    Thread thread =
        new Thread(
            () -> {
              try {
                run.call();
              } catch (RuntimeException expected) {
                // The tool surfaces the interruption as a failure; delivery is what matters.
              }
            });
    thread.start();
    assertTrue(tool.entered.await(15, TimeUnit.SECONDS), "the tool started");
    run.requestInterrupt();
    thread.join(TimeUnit.SECONDS.toMillis(10));
    assertFalse(thread.isAlive(), "the runner thread must receive the interruption");
  }

  /**
   * ToolRun unit: the startup/interruption race, hammered. Every iteration must end in exactly one
   * of two states — cancelled before start (tool never invoked) or started (invoked once) — never
   * executed-without-being-started, never stuck.
   */
  @Test
  void toolRunStartupRaceKeepsExactlyOneOutcome() throws Exception {
    for (int i = 0; i < 100; i++) {
      CountingTool tool = new CountingTool();
      ToolRun run =
          new ToolRun(
              tool,
              new ToolInvocation(UUID.randomUUID(), UUID.randomUUID(), "run:1", 1),
              "{}",
              UUID.randomUUID(),
              UUID.randomUUID());
      CountDownLatch gate = new CountDownLatch(1);
      AtomicReference<Throwable> callError = new AtomicReference<>();
      Thread caller =
          new Thread(
              () -> {
                try {
                  gate.await();
                  run.call();
                } catch (Throwable t) {
                  callError.set(t);
                }
              });
      Thread interrupter =
          new Thread(
              () -> {
                try {
                  gate.await();
                } catch (InterruptedException e) {
                  return;
                }
                run.requestInterrupt();
              });
      caller.start();
      interrupter.start();
      gate.countDown();
      caller.join(TimeUnit.SECONDS.toMillis(10));
      interrupter.join(TimeUnit.SECONDS.toMillis(10));
      assertFalse(caller.isAlive(), "iteration " + i + ": call() stuck");
      if (tool.entries.get() == 0) {
        assertTrue(
            callError.get() instanceof ToolRun.NotStartedException,
            "iteration "
                + i
                + ": not invoked ⇒ must be cancelled-before-start, got "
                + callError.get());
      } else {
        assertEquals(1, tool.entries.get(), "iteration " + i + ": invoked at most once");
      }
    }
  }

  /**
   * The heartbeat scheduler is parallel: one heartbeat stuck inside a blocked renewal must not
   * stall the renewals of every other active task. (On the old single-thread scheduler this test
   * fails: B never gets a tick while A is blocked.)
   */
  @Test
  void oneBlockedHeartbeatDoesNotStallTheOthers() throws Exception {
    ScheduledExecutorService scheduler = AgentEngine.newHeartbeatScheduler();
    try {
      CountDownLatch aEntered = new CountDownLatch(1);
      CountDownLatch releaseA = new CountDownLatch(1);
      TaskClaimHeartbeat.Renewer blockedRenewer =
          () -> {
            aEntered.countDown();
            try {
              releaseA.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return true;
          };
      AtomicInteger bCalls = new AtomicInteger();
      CountDownLatch bThirdCall = new CountDownLatch(1);
      TaskClaimHeartbeat.Renewer countingRenewer =
          () -> {
            if (bCalls.incrementAndGet() >= 3) {
              bThirdCall.countDown();
            }
            return true;
          };
      try (TaskClaimHeartbeat a = TaskClaimHeartbeat.start(scheduler, blockedRenewer, 1);
          TaskClaimHeartbeat b = TaskClaimHeartbeat.start(scheduler, countingRenewer, 1)) {
        assertTrue(
            aEntered.await(15, TimeUnit.SECONDS), "heartbeat A is inside its blocked renewal");
        assertTrue(
            bThirdCall.await(15, TimeUnit.SECONDS),
            "heartbeat B kept renewing while A was blocked");
        releaseA.countDown();
      }
    } finally {
      scheduler.shutdownNow();
    }
  }

  /**
   * A renewal statement blocked on a row lock must be freed by its JDBC query timeout (lease 3 ⇒ 1
   * second) as a transient error — not hang until the lock goes away.
   */
  @Test
  void renewalIsBoundedByAQueryTimeout() throws Exception {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.lock");
    UUID runId =
        repository
            .createRunWithPlan(
                tenantId,
                userId,
                "test.lock",
                "obj",
                "AUTONOMOUS",
                null,
                "{}",
                List.of(new PlanTask("test.count", "READ", "{}")))
            .runId();
    AgentTaskRow task = repository.listTasks(tenantId, userId, runId).get(0);
    ClaimOutcome claim = repository.claimTask(tenantId, userId, runId, task.id(), "exec-1", 30);
    assertTrue(claim.claimed());

    Connection lock = admin.getDataSource().getConnection();
    try {
      lock.setAutoCommit(false);
      try (Statement statement = lock.createStatement()) {
        statement.execute(
            "UPDATE public.agent_tasks SET updated_at = now() WHERE id = '" + task.id() + "'");
      }
      long startedNanos = System.nanoTime();
      assertThrows(
          DataAccessException.class,
          () ->
              repository.renewTaskClaim(tenantId, userId, task.id(), "exec-1", claim.attempt(), 3));
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
      assertTrue(
          elapsedMs < 15_000, "the query timeout must free the renewal, took " + elapsedMs + "ms");
      assertTrue(
          elapsedMs >= 800, "the renewal should wait for its timeout, took " + elapsedMs + "ms");
    } finally {
      lock.rollback();
      lock.close();
    }
    assertTrue(
        repository.renewTaskClaim(tenantId, userId, task.id(), "exec-1", claim.attempt(), 30));
  }

  /**
   * Finding 10A stress: the maximum number of simultaneous heartbeats the design allows — one per
   * tool thread (4 in production) — each renewing at near-worst-case latency (a renewal taking 60%
   * of the renewal interval, every time). On the production scheduler every heartbeat must keep
   * cycling without falling behind or declaring loss. (Serialized on one thread, four 600ms
   * renewals plus the interval would take 3.4s per round and lag immediately.)
   */
  @Test
  void heartbeatSchedulerServicesTheMaximumClaimsAtNearWorstCaseLatency() throws Exception {
    ScheduledExecutorService scheduler = AgentEngine.newHeartbeatScheduler();
    try {
      int maxClaims = 4; // == production TOOL_THREADS: claims are born only at execution time.
      List<AtomicInteger> completions = new ArrayList<>();
      List<TaskClaimHeartbeat> heartbeats = new ArrayList<>();
      for (int i = 0; i < maxClaims; i++) {
        AtomicInteger counter = new AtomicInteger();
        completions.add(counter);
        heartbeats.add(
            TaskClaimHeartbeat.start(
                scheduler,
                () -> {
                  try {
                    Thread.sleep(600);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  counter.incrementAndGet();
                  return true;
                },
                1));
      }
      try {
        Thread.sleep(7000);
        for (int i = 0; i < maxClaims; i++) {
          assertTrue(
              completions.get(i).get() >= 3,
              "heartbeat " + i + " completed only " + completions.get(i).get() + " renewals");
          assertFalse(heartbeats.get(i).claimLost());
        }
      } finally {
        heartbeats.forEach(TaskClaimHeartbeat::close);
      }
    } finally {
      scheduler.shutdownNow();
    }
  }

  /**
   * Finding 10B: connection ACQUISITION is bounded separately from statement execution. With the
   * pool exhausted (the test pool has exactly one connection, held here), a renewal must fail
   * within the documented acquisition bound (the 5s connection-timeout from application.yaml)
   * rather than blocking for the 30s Hikari default — and the failure is transient: once a
   * connection is available the same renewal succeeds, the fence untouched. (That a thrown renewal
   * is treated as transient and never as claim loss is proven at the heartbeat level by {@code
   * heartbeatTreatsRenewerFailuresAsTransient}.)
   */
  @Test
  void renewalFailsBoundedWhenThePoolIsExhausted() throws Exception {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.pool");
    UUID runId =
        repository
            .createRunWithPlan(
                tenantId,
                userId,
                "test.pool",
                "obj",
                "AUTONOMOUS",
                null,
                "{}",
                List.of(new PlanTask("test.count", "READ", "{}")))
            .runId();
    AgentTaskRow task = repository.listTasks(tenantId, userId, runId).get(0);
    ClaimOutcome claim = repository.claimTask(tenantId, userId, runId, task.id(), "exec-1", 30);
    assertTrue(claim.claimed());

    Connection held = dataSource.getConnection(); // the test pool's only connection
    try {
      long startedNanos = System.nanoTime();
      // The failure surfaces at transaction begin: the pool refuses acquisition with a
      // SQLTransientConnectionException once its 5s timeout lapses.
      CannotCreateTransactionException thrown =
          assertThrows(
              CannotCreateTransactionException.class,
              () ->
                  repository.renewTaskClaim(
                      tenantId, userId, task.id(), "exec-1", claim.attempt(), 30));
      assertTrue(
          thrown.getCause() instanceof SQLTransientConnectionException,
          "the refusal must be the acquisition timeout, got: " + thrown.getCause());
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
      assertTrue(
          elapsedMs < 15_000,
          "acquisition must fail within the documented bound, took " + elapsedMs + "ms");
      assertTrue(
          elapsedMs >= 3_500,
          "acquisition should wait for its configured timeout (~5s), took " + elapsedMs + "ms");
    } finally {
      held.close();
    }
    assertTrue(
        repository.renewTaskClaim(tenantId, userId, task.id(), "exec-1", claim.attempt(), 30),
        "once a connection is available the renewal succeeds — the failure was transient");
  }

  /**
   * Finding 11: after a transient failure the heartbeat must retry PROMPTLY, not after a full
   * success interval. Under the old fixed-delay schedule, a maximum-duration failure (here: a 3s
   * attempt against a deliberately production-like 6s interval) pushed the next attempt a full
   * interval past the failure's end — with production numbers (10s interval, ~10s attempt) that
   * lands at or after the 30s expiry, and the claim dies despite the tool still running. Here the
   * gap between the failed attempt's end and the retry's start must be the short failure delay
   * (~1s), nowhere near the 6s interval.
   */
  @Test
  void heartbeatRetriesPromptlyAfterAMaximumDurationFailure() throws Exception {
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      AtomicInteger calls = new AtomicInteger();
      AtomicReference<Long> firstAttemptEndNanos = new AtomicReference<>();
      AtomicReference<Long> retryStartNanos = new AtomicReference<>();
      CountDownLatch retried = new CountDownLatch(1);
      TaskClaimHeartbeat.Renewer renewer =
          () -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
              try {
                Thread.sleep(3000); // a near-maximum-duration attempt…
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              firstAttemptEndNanos.set(System.nanoTime());
              throw new RuntimeException("database unavailable"); // …that fails transiently
            }
            retryStartNanos.compareAndSet(null, System.nanoTime());
            retried.countDown();
            return true;
          };
      try (TaskClaimHeartbeat heartbeat = TaskClaimHeartbeat.start(scheduler, renewer, 6)) {
        assertTrue(retried.await(20, TimeUnit.SECONDS), "the failed renewal was retried");
        long gapMs =
            TimeUnit.NANOSECONDS.toMillis(retryStartNanos.get() - firstAttemptEndNanos.get());
        assertTrue(
            gapMs <= 2500,
            "the retry must start ~1s after the failure, not a full interval later; gap was "
                + gapMs
                + "ms");
        assertFalse(heartbeat.claimLost());
      }
    } finally {
      scheduler.shutdownNow();
    }
  }

  /**
   * Finding 11: repeated transient failures never add up to a claim-loss declaration — loss is only
   * ever the renewer returning false. Five failures in a row, each retried at the failure delay,
   * and the sixth attempt succeeds: with a 3s success interval, fixed-delay scheduling would need
   * ~18s for six attempts; the prompt-retry schedule lands them in ~8s.
   */
  @Test
  void repeatedTransientFailuresNeverSignalLossAndEventuallyRenew() throws Exception {
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      AtomicInteger calls = new AtomicInteger();
      CountDownLatch sixthCall = new CountDownLatch(1);
      TaskClaimHeartbeat.Renewer renewer =
          () -> {
            int call = calls.incrementAndGet();
            if (call >= 6) {
              sixthCall.countDown();
              return true;
            }
            throw new RuntimeException("database unavailable");
          };
      try (TaskClaimHeartbeat heartbeat = TaskClaimHeartbeat.start(scheduler, renewer, 3)) {
        assertTrue(
            sixthCall.await(15, TimeUnit.SECONDS),
            "five transient failures were each retried promptly");
        assertFalse(heartbeat.claimLost(), "transient failures never declare the claim lost");
      }
    } finally {
      scheduler.shutdownNow();
    }
  }

  /** Finding 11: renewals for one claim never overlap — attempts are strictly serialized. */
  @Test
  void renewalsForOneClaimNeverOverlap() throws Exception {
    ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(4);
    try {
      AtomicInteger inFlight = new AtomicInteger();
      AtomicInteger maxInFlight = new AtomicInteger();
      AtomicInteger calls = new AtomicInteger();
      TaskClaimHeartbeat.Renewer renewer =
          () -> {
            calls.incrementAndGet();
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            try {
              Thread.sleep(300);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            } finally {
              inFlight.decrementAndGet();
            }
            return true;
          };
      try (TaskClaimHeartbeat heartbeat = TaskClaimHeartbeat.start(scheduler, renewer, 1)) {
        Thread.sleep(4000);
        assertFalse(heartbeat.claimLost());
      }
      assertTrue(calls.get() >= 2, "renewals kept cycling, got " + calls.get());
      assertEquals(1, maxInFlight.get(), "renewal attempts for one claim must never overlap");
    } finally {
      scheduler.shutdownNow();
    }
  }

  /** Seconds of lease remaining on the task's claim, by the DATABASE clock (admin poll). */
  private double claimSecondsRemaining(UUID taskId) {
    return admin
        .queryForObject(
            "SELECT extract(epoch from (claim_expires_at - clock_timestamp()))"
                + " FROM public.agent_tasks WHERE id = ?",
            Double.class,
            taskId)
        .doubleValue();
  }

  /** True once the task's claim has expired by the DATABASE clock (admin poll). */
  private boolean claimExpiredByDatabaseClock(UUID taskId) {
    return admin.queryForObject(
        "SELECT claim_expires_at <= clock_timestamp() FROM public.agent_tasks WHERE id = ?",
        Boolean.class,
        taskId);
  }

  /**
   * Finding 11 regression (migrations V10–V11): a renewal that reaches the task row while its claim
   * is live, but whose update only lands after the lease expired in wall-clock time (blocked on the
   * task row's lock), must NOT renew. Two stale-evaluation layers are pinned here: V9's check used
   * {@code now()} (the transaction-start timestamp), and even V10's {@code clock_timestamp()}
   * predicate was evaluated before the lock wait, so an aborting blocker left the early evaluation
   * in force. V11 locks the row first (SELECT ... FOR UPDATE) and evaluates the fence and expiry in
   * procedural code while holding the lock: the renewal returns false, and a takeover by another
   * executor proves the claim was genuinely dead. (This test failed against V10 in CI — that
   * failure is how the second layer was found.) All timing is gated on the database clock (polls of
   * the claim row), never on JVM sleeps: the renewal is started only when the database says ~1.2s
   * of lease remain (it provably reaches the row before expiry, and its 2s statement timeout cannot
   * fire before the release), and the lock is released only once the database says the claim has
   * expired.
   */
  @Test
  void renewalCannotResurrectAClaimThatExpiredWhileItWasBlocked() throws Exception {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.stale");
    UUID runId =
        repository
            .createRunWithPlan(
                tenantId,
                userId,
                "test.stale",
                "obj",
                "AUTONOMOUS",
                null,
                "{}",
                List.of(new PlanTask("test.count", "READ", "{}")))
            .runId();
    AgentTaskRow task = repository.listTasks(tenantId, userId, runId).get(0);
    // A 3-second lease: the claim expires 3s from now, by the database clock.
    ClaimOutcome claim = repository.claimTask(tenantId, userId, runId, task.id(), "exec-1", 3);
    assertTrue(claim.claimed());

    Connection lock = admin.getDataSource().getConnection();
    try {
      lock.setAutoCommit(false);
      try (Statement statement = lock.createStatement()) {
        statement.execute(
            "UPDATE public.agent_tasks SET updated_at = now() WHERE id = '" + task.id() + "'");
      }
      // Start the renewal only when ~1.2s of lease remain: its transaction begins while the
      // claim is still live (under V9 its now() would pass the check), and its UPDATE then
      // blocks on the lock above.
      long gateDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (claimSecondsRemaining(task.id()) > 1.2) {
        assertTrue(System.nanoTime() < gateDeadline, "the lease-remaining gate never opened");
        Thread.sleep(50);
      }
      AtomicReference<Boolean> renewed = new AtomicReference<>();
      AtomicReference<Throwable> renewalError = new AtomicReference<>();
      Thread renewalThread =
          new Thread(
              () -> {
                try {
                  renewed.set(
                      repository.renewTaskClaim(
                          tenantId, userId, task.id(), "exec-1", claim.attempt(), 30));
                } catch (Throwable t) {
                  renewalError.set(t);
                }
              });
      renewalThread.start();
      // Release the lock only once the database clock says the claim has expired. The
      // renewal's total blocked time is ~1.3s — inside its 2s statement timeout.
      gateDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!claimExpiredByDatabaseClock(task.id())) {
        assertTrue(System.nanoTime() < gateDeadline, "the claim never expired");
        Thread.sleep(50);
      }
      lock.rollback();
      renewalThread.join(TimeUnit.SECONDS.toMillis(15));
      assertFalse(renewalThread.isAlive(), "the blocked renewal completed");
      assertTrue(
          renewalError.get() == null, "the renewal must answer, not throw: " + renewalError.get());
      assertEquals(
          Boolean.FALSE,
          renewed.get(),
          "a renewal executing after wall-clock expiry must not resurrect the claim");
    } finally {
      lock.rollback();
      lock.close();
    }
    // The claim really is dead: another executor takes it over.
    assertTrue(
        repository.claimTask(tenantId, userId, runId, task.id(), "exec-2", 30).claimed(),
        "an expired claim is takeable by another executor");
  }

  /**
   * The run's tenant is published onto the tool thread for the duration of the invocation and
   * cleared afterwards, so a tenant-scoped tool reaches tenant data through the same fail-closed
   * context as the rest of the stack.
   */
  @Test
  void toolRunPublishesTheRunsTenantAndClearsItAfterwards() {
    UUID tenantId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
    AtomicReference<String> seenTenant = new AtomicReference<>();
    AtomicReference<String> seenUser = new AtomicReference<>();
    ToolHandler tool =
        new DefinedTool(
            "test.tenant_context",
            RiskClass.READ,
            input -> {
              seenTenant.set(
                  TenantContext.current().map(TenantContext.Values::tenantId).orElse(null));
              seenUser.set(TenantContext.current().map(TenantContext.Values::userId).orElse(null));
              return "{}";
            });

    ToolRun run =
        new ToolRun(
            tool,
            new ToolInvocation(UUID.randomUUID(), UUID.randomUUID(), "run:1", 1),
            "{}",
            tenantId,
            userId);

    assertTrue(TenantContext.current().isEmpty(), "the caller must not carry a tenant context");
    assertEquals("{}", run.call());
    assertEquals(tenantId.toString(), seenTenant.get(), "the tool saw the run's tenant");
    assertEquals(userId.toString(), seenUser.get(), "the tool saw the run's user");
    assertTrue(
        TenantContext.current().isEmpty(),
        "the tool thread's context must be cleared after the invocation");
  }

  /**
   * Two sequential invocations with different tenants on the SAME thread: the second must see its
   * own tenant. A pooled thread is reused, so this is the test that proves one run's context never
   * leaks into the next assignment.
   */
  @Test
  void aPooledThreadNeverLeaksOneRunsTenantIntoTheNext() {
    UUID firstTenant = UUID.randomUUID();
    UUID secondTenant = UUID.randomUUID();
    AtomicReference<String> seen = new AtomicReference<>();
    ToolHandler tool =
        new DefinedTool(
            "test.tenant_sequence",
            RiskClass.READ,
            input -> {
              seen.set(TenantContext.current().map(TenantContext.Values::tenantId).orElse(null));
              return "{}";
            });

    ToolRun first =
        new ToolRun(
            tool,
            new ToolInvocation(UUID.randomUUID(), UUID.randomUUID(), "run:1", 1),
            "{}",
            firstTenant,
            UUID.randomUUID());
    ToolRun second =
        new ToolRun(
            tool,
            new ToolInvocation(UUID.randomUUID(), UUID.randomUUID(), "run:2", 1),
            "{}",
            secondTenant,
            UUID.randomUUID());

    assertTrue(TenantContext.current().isEmpty(), "the caller must not carry a tenant context");
    assertEquals("{}", first.call());
    assertEquals(firstTenant.toString(), seen.get(), "the first run saw its own tenant");
    assertTrue(TenantContext.current().isEmpty(), "the context must be cleared between runs");

    assertEquals("{}", second.call());
    assertEquals(
        secondTenant.toString(),
        seen.get(),
        "the second run on the same thread must see its own tenant, not the first run's");
    assertTrue(TenantContext.current().isEmpty(), "the context must be cleared after the last run");
  }

  /** A tool that throws still leaves the context cleared on the exit path. */
  @Test
  void aThrowingToolStillClearsTheTenantContext() {
    UUID tenantId = UUID.randomUUID();
    ToolHandler tool =
        new DefinedTool(
            "test.tenant_throwing",
            RiskClass.READ,
            input -> {
              throw new IllegalStateException("boom");
            });
    ToolRun run =
        new ToolRun(
            tool,
            new ToolInvocation(UUID.randomUUID(), UUID.randomUUID(), "run:1", 1),
            "{}",
            tenantId,
            UUID.randomUUID());

    assertThrows(IllegalStateException.class, run::call);
    assertTrue(
        TenantContext.current().isEmpty(), "the context must be cleared even when the tool throws");
  }

  // -- Task-output binding ----------------------------------------------------------

  /** A READ proposal tool and a SENSITIVE_WRITE apply tool recording what it received. */
  static final class ProposalApplyTools {
    final AtomicInteger applyEntries = new AtomicInteger();
    final AtomicReference<String> applyInput = new AtomicReference<>();
    final ToolHandler propose =
        new DefinedTool(
            "test.propose", RiskClass.READ, input -> "{\"proposal\":\"exact-bytes\",\"n\":7}");
    final ToolHandler apply =
        new DefinedTool(
            "test.apply",
            RiskClass.SENSITIVE_WRITE,
            input -> {
              applyEntries.incrementAndGet();
              applyInput.set(input);
              return "{\"applied\":true}";
            });
  }

  /**
   * The proposal -> apply chain: the READ proposal runs, the SENSITIVE_WRITE apply parks for a
   * human decision with the proposal persisted in the run, and only after an owner (not the
   * initiator) approves does the apply tool receive the proposal output verbatim. Re-executing the
   * settled run repeats nothing.
   */
  @Test
  void boundApplyReceivesTheProposalOutputOnlyAfterApproval() {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID initiator = fixture[1];
    register(tenantId, initiator, "test.binding");
    ProposalApplyTools tools = new ProposalApplyTools();
    AgentEngine engine =
        engineFor(
            immediatePlanner(
                "test.binding",
                List.of(
                    new AgentPlanner.PlannedTask("test.propose", "{}"),
                    AgentPlanner.PlannedTask.fromTaskOutput("test.apply", 1))),
            List.of(tools.propose, tools.apply));

    AgentData.Run parked =
        engine.createAndStart(
            tenantId, initiator, "test.binding", "obj", RunMode.AUTONOMOUS, "bind-key", "{}");
    assertEquals("WAITING_APPROVAL", parked.state());
    assertEquals(0, tools.applyEntries.get(), "sensitive apply must not run before approval");
    List<AgentTaskRow> tasks = repository.listTasks(tenantId, initiator, parked.id());
    assertEquals("SUCCEEDED", tasks.get(0).state());
    assertEquals("WAITING_APPROVAL", tasks.get(1).state());
    assertEquals("{\"$taskOutput\":1}", tasks.get(1).inputJson().replace(" ", ""));

    UUID approvalId = repository.listApprovals(tenantId, initiator, "PENDING").get(0).id();
    UUID decider = UUID.randomUUID();
    admin.update(
        "INSERT INTO public.users (id, external_subject) VALUES (?, ?)", decider, "sub-" + decider);
    admin.update(
        "INSERT INTO public.memberships (user_id, tenant_id, role) VALUES (?, ?, 'owner')",
        decider,
        tenantId);
    AgentData.Run finished =
        engine.decideApproval(tenantId, decider, "owner", approvalId, "APPROVED", "ok");
    assertEquals("SUCCEEDED", finished.state());
    assertEquals(1, tools.applyEntries.get());
    // jsonb may reorder object keys in storage; the content must be the proposal exactly.
    String received = tools.applyInput.get().replace(" ", "");
    assertTrue(received.contains("\"proposal\":\"exact-bytes\""));
    assertTrue(received.contains("\"n\":7"));

    // Retry / repeated execution of the settled run re-invokes nothing.
    assertEquals("SUCCEEDED", engine.execute(tenantId, initiator, parked.id()).state());
    assertEquals(1, tools.applyEntries.get());
  }

  /** A malformed or forward reference fails at plan time: no run is persisted. */
  @Test
  void invalidTaskOutputReferenceLeavesNoRunBehind() {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.badbinding");
    ProposalApplyTools tools = new ProposalApplyTools();
    AgentEngine engine =
        engineFor(
            immediatePlanner(
                "test.badbinding",
                List.of(
                    new AgentPlanner.PlannedTask("test.propose", "{}"),
                    new AgentPlanner.PlannedTask(
                        "test.apply", "{\"$taskOutput\":1,\"runId\":\"elsewhere\"}"))),
            List.of(tools.propose, tools.apply));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            engine.createAndStart(
                tenantId, userId, "test.badbinding", "obj", RunMode.AUTONOMOUS, "bad-key", "{}"));
    assertTrue(repository.listRuns(tenantId, userId).isEmpty());
    assertEquals(0, tools.applyEntries.get());
  }

  /** A failed predecessor fails the run; the bound apply tool is never invoked. */
  @Test
  void failedPredecessorNeverReachesTheBoundApply() {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID userId = fixture[1];
    register(tenantId, userId, "test.failbinding");
    ProposalApplyTools tools = new ProposalApplyTools();
    ToolHandler failing =
        new DefinedTool(
            "test.propose",
            RiskClass.READ,
            input -> {
              throw new IllegalStateException("proposal failed");
            });
    AgentEngine engine =
        engineFor(
            immediatePlanner(
                "test.failbinding",
                List.of(
                    new AgentPlanner.PlannedTask("test.propose", "{}"),
                    AgentPlanner.PlannedTask.fromTaskOutput("test.apply", 1))),
            List.of(failing, tools.apply));

    AgentData.Run run =
        engine.createAndStart(
            tenantId, userId, "test.failbinding", "obj", RunMode.AUTONOMOUS, "fail-bind", "{}");
    assertEquals("FAILED", run.state());
    assertEquals(0, tools.applyEntries.get());
  }

  /** Another tenant can neither see the run nor decide its approval. */
  @Test
  void boundRunIsInvisibleToAnotherTenant() {
    UUID[] fixture = tenantAndUser();
    UUID tenantId = fixture[0];
    UUID initiator = fixture[1];
    register(tenantId, initiator, "test.tenantbinding");
    ProposalApplyTools tools = new ProposalApplyTools();
    AgentEngine engine =
        engineFor(
            immediatePlanner(
                "test.tenantbinding",
                List.of(
                    new AgentPlanner.PlannedTask("test.propose", "{}"),
                    AgentPlanner.PlannedTask.fromTaskOutput("test.apply", 1))),
            List.of(tools.propose, tools.apply));
    AgentData.Run parked =
        engine.createAndStart(
            tenantId, initiator, "test.tenantbinding", "obj", RunMode.AUTONOMOUS, "tb-key", "{}");
    assertEquals("WAITING_APPROVAL", parked.state());
    UUID approvalId = repository.listApprovals(tenantId, initiator, "PENDING").get(0).id();

    UUID[] other = tenantAndUser();
    assertThrows(
        IllegalArgumentException.class, () -> engine.execute(other[0], other[1], parked.id()));
    assertThrows(
        IllegalArgumentException.class,
        () -> engine.decideApproval(other[0], other[1], "owner", approvalId, "APPROVED", "x"));
    assertEquals(0, tools.applyEntries.get());
  }
}
