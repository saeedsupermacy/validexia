package com.validexia.agents.application;

import com.validexia.agents.domain.ModeGate;
import com.validexia.agents.domain.RiskClass;
import com.validexia.agents.domain.RunMode;
import com.validexia.agents.domain.RunState;
import com.validexia.agents.domain.TaskState;
import com.validexia.agents.infrastructure.AgentsRepository;
import com.validexia.agents.infrastructure.AgentsRepository.AgentApprovalRow;
import com.validexia.agents.infrastructure.AgentsRepository.AgentRunRow;
import com.validexia.agents.infrastructure.AgentsRepository.AgentTaskRow;
import com.validexia.agents.infrastructure.AgentsRepository.ClaimLostException;
import com.validexia.agents.infrastructure.AgentsRepository.ClaimOutcome;
import com.validexia.agents.infrastructure.AgentsRepository.CreateRunResult;
import com.validexia.agents.infrastructure.AgentsRepository.PlanTask;
import com.validexia.audit.AuditService;
import com.validexia.platform.errors.ApiException;
import com.validexia.platform.security.ReviewerRole;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * The orchestration engine: creates runs from registered planners, persists their tasks, and
 * executes them in order under the run's autonomy mode. Every state change goes through the
 * repository's compare-and-swap transitions, so execution is resumable: a run that stopped —
 * waiting for approval, or because the process died mid-task — continues from its persisted state
 * without repeating completed tasks. Tasks are executed under leases with fencing (migration V7):
 * an executor claims a task before touching it, only the claim owner can park or complete it, and a
 * takeover is possible only after the lease expires — so concurrent executors divide a run's work
 * instead of duplicating it, and stale executors cannot commit state. A run and its plan are
 * persisted atomically (migration V8): the plan is computed first, then committed with the run in a
 * single transaction, so no caller can ever observe — let alone execute or settle — a partially
 * initialized run. Every meaningful transition is written to the audit chain with the run's
 * initiating user as the actor, and only by the executor whose transition actually won.
 */
@Service
public class AgentEngine {

  /**
   * How long a task claim lasts before another executor may treat the owner as dead and take over.
   * The database validates the range (1..3600 seconds, migration V8). While a tool invocation is
   * running, its owner renews the claim well before expiry (migration V9), so the lease of a live
   * invocation does not lapse: expiry means the owner actually stopped renewing.
   */
  private static final int LEASE_SECONDS = 30;

  /**
   * Soft execution budget for one tool invocation — NOT a termination guarantee. When an invocation
   * exceeds the budget, the engine requests interruption of the tool's thread and then keeps
   * waiting until the invocation has actually ended; only then is an outcome recorded. A tool that
   * ignores interruption keeps running, and its task stays RUNNING under its heartbeat-held claim
   * rather than being falsely marked FAILED — the engine never treats an operation as terminated
   * merely because interruption was requested. Hard termination of uncooperative code would require
   * process isolation, which the engine deliberately does not claim (see the concurrency audit,
   * Finding 7).
   */
  private static final int EXECUTION_BUDGET_SECONDS = 20;

  /** Bounded tool-execution capacity: at most this many invocations run at once... */
  private static final int TOOL_THREADS = 4;

  /**
   * ...and at most this many more assignments wait for a supervisor. Queued assignments hold NO
   * claim (a supervisor claims a task only when it is about to invoke it — Finding 10), so this
   * queue costs no heartbeats. Beyond it, submissions are rejected before anything is claimed.
   */
  private static final int TOOL_QUEUE_CAPACITY = 16;

  private final AgentsRepository repository;
  private final AgentRegistry agents;
  private final ToolRegistry tools;
  private final AuditService audit;
  private final int leaseSeconds;
  private final int executionBudgetSeconds;
  private final ExecutorService supervisorExecutor;
  private final ExecutorService toolExecutor;
  private final ScheduledExecutorService heartbeatScheduler;

  @Autowired
  public AgentEngine(
      AgentsRepository repository, AgentRegistry agents, ToolRegistry tools, AuditService audit) {
    this(
        repository,
        agents,
        tools,
        audit,
        LEASE_SECONDS,
        EXECUTION_BUDGET_SECONDS,
        TOOL_THREADS,
        TOOL_QUEUE_CAPACITY);
  }

  AgentEngine(
      AgentsRepository repository,
      AgentRegistry agents,
      ToolRegistry tools,
      AuditService audit,
      int leaseSeconds,
      int executionBudgetSeconds,
      int toolThreads,
      int toolQueueCapacity) {
    if (leaseSeconds < 1 || executionBudgetSeconds < 1 || executionBudgetSeconds >= leaseSeconds) {
      throw new IllegalArgumentException(
          "execution budget must be positive and below the lease duration");
    }
    if (toolThreads < 1 || toolQueueCapacity < 0) {
      throw new IllegalArgumentException("tool execution capacity must be positive");
    }
    this.repository = repository;
    this.agents = agents;
    this.tools = tools;
    this.audit = audit;
    this.leaseSeconds = leaseSeconds;
    this.executionBudgetSeconds = executionBudgetSeconds;
    BlockingQueue<Runnable> queue =
        toolQueueCapacity == 0
            ? new SynchronousQueue<>()
            : new ArrayBlockingQueue<>(toolQueueCapacity);
    this.supervisorExecutor =
        new ThreadPoolExecutor(
            toolThreads,
            toolThreads,
            0L,
            TimeUnit.MILLISECONDS,
            queue,
            runnable -> {
              Thread thread = new Thread(runnable, "agent-invocation-supervisor");
              thread.setDaemon(true);
              return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());
    // The tool pool itself never queues: only supervisors submit to it, each supervisor has at
    // most one invocation outstanding, and there are exactly as many supervisors as tool
    // threads — every submission is a direct handoff to a waiting thread.
    this.toolExecutor =
        new ThreadPoolExecutor(
            toolThreads,
            toolThreads,
            0L,
            TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(),
            runnable -> {
              Thread thread = new Thread(runnable, "agent-tool-invocation");
              thread.setDaemon(true);
              return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());
    this.heartbeatScheduler = newHeartbeatScheduler();
  }

  /**
   * The heartbeat scheduler is a bounded PARALLEL pool, never a single thread: one task's slow or
   * blocked renewal must not delay renewals for every other active task (PR #3 review). Its size
   * matches the maximum number of simultaneous claims — one per tool thread, because supervisors
   * claim tasks only at the moment of execution (Finding 10) — so every live claim's renewal can be
   * in flight at once, with none queueing behind another. A renewal attempt's enforceable bound is
   * its connection acquisition (pool timeout, application.yaml) plus its statement time (JDBC
   * timeout in {@code AgentsRepository}) — about 7 seconds; the transaction commit that follows is
   * a single small round trip with no hard client-side bound, and is accounted for honestly as such
   * in the audit. Failed attempts retry after 1 second, not a full interval (Finding 11).
   */
  private static final int HEARTBEAT_THREADS = 4;

  static ScheduledExecutorService newHeartbeatScheduler() {
    return Executors.newScheduledThreadPool(
        HEARTBEAT_THREADS,
        runnable -> {
          Thread thread = new Thread(runnable, "agent-claim-heartbeat");
          thread.setDaemon(true);
          return thread;
        });
  }

  /**
   * Creates a run (idempotently when a key is given) and starts execution. The plan is computed
   * BEFORE anything is persisted — a planner failure leaves no run behind — and the run and its
   * complete plan then commit in a single transaction (migration V8). A duplicate caller with the
   * same idempotency key receives the already-committed run and plan; it can never observe a
   * partially initialized one.
   */
  public AgentData.Run createAndStart(
      UUID tenantId,
      UUID userId,
      String agentKey,
      String objective,
      RunMode mode,
      @Nullable String idempotencyKey,
      String contextJson) {
    AgentPlanner planner = agents.require(agentKey);
    List<AgentPlanner.PlannedTask> planned = planner.plan(objective, contextJson);
    List<PlanTask> plan = new ArrayList<>(planned.size());
    for (int i = 0; i < planned.size(); i++) {
      AgentPlanner.PlannedTask task = planned.get(i);
      ToolHandler tool = tools.require(task.toolKey());
      // Task-output references are validated before anything is persisted: a malformed or
      // forward/self reference fails the plan here, leaving no run behind (same contract as a
      // planner failure). Sequence numbers are 1-based in plan order (migration V8).
      TaskOutputBinding.validatePlanInput(task.inputJson(), i + 1);
      plan.add(new PlanTask(task.toolKey(), tool.riskClass().name(), task.inputJson()));
    }
    CreateRunResult created =
        repository.createRunWithPlan(
            tenantId, userId, agentKey, objective, mode.name(), idempotencyKey, contextJson, plan);
    UUID runId = created.runId();
    if (created.wasCreated()) {
      audit.appendForTenant(
          tenantId,
          userId,
          "AGENT_RUN_CREATED",
          "agent_run",
          runId.toString(),
          "{\"agentKey\":\"" + agentKey + "\",\"mode\":\"" + mode.name() + "\"}");
    }
    return AgentData.Run.from(executeRow(tenantId, userId, runId));
  }

  /** Continues a run from its persisted state. Safe to call repeatedly. */
  public AgentData.Run execute(UUID tenantId, UUID userId, UUID runId) {
    return AgentData.Run.from(executeRow(tenantId, userId, runId));
  }

  private AgentRunRow executeRow(UUID tenantId, UUID userId, UUID runId) {
    // Every execute() call is a distinct executor. Tasks are claimed under a lease owned by
    // this id and fenced by the claim's attempt number, so a stale executor can never commit
    // state after losing a task (migration V7; see the concurrency audit in docs/agents).
    String executorId = UUID.randomUUID().toString();
    AgentRunRow run = requireRunRow(tenantId, userId, runId);
    RunState state = RunState.valueOf(run.state());
    if (state == RunState.SUCCEEDED || state == RunState.FAILED || state == RunState.CANCELLED) {
      return run;
    }
    if (!run.planReady()) {
      // Plan initialization is incomplete (only possible for a run created outside the
      // atomic path). Such a run must never be executed or settled: an empty task list here
      // means "not yet initialized", not "nothing to do". Readiness is explicit state
      // (migration V8), never inferred from the task count.
      return run;
    }
    if (state == RunState.PENDING) {
      if (!repository.transitionRun(
          tenantId, userId, runId, RunState.PENDING.name(), RunState.RUNNING.name(), null, null)) {
        return requireRunRow(tenantId, userId, runId);
      }
      run = requireRunRow(tenantId, userId, runId);
    } else if (state == RunState.WAITING_APPROVAL) {
      boolean stillWaiting =
          repository.listTasks(tenantId, userId, runId).stream()
              .anyMatch(t -> TaskState.valueOf(t.state()) == TaskState.WAITING_APPROVAL);
      if (stillWaiting) {
        return run;
      }
      if (!repository.transitionRun(
          tenantId,
          userId,
          runId,
          RunState.WAITING_APPROVAL.name(),
          RunState.RUNNING.name(),
          null,
          null)) {
        return requireRunRow(tenantId, userId, runId);
      }
      run = requireRunRow(tenantId, userId, runId);
    }
    // A RUNNING run may be entered freely: every task is claimed under a lease before it is
    // touched, so concurrent executors divide the work instead of duplicating it.

    RunMode mode = RunMode.valueOf(run.mode());
    // A task a human already approved must not be parked again: the approval IS the gate
    // decision for that task. (Approvals are unique per task, and a decided approval cannot
    // be re-requested — re-parking would also violate that uniqueness.)
    Set<UUID> approvedTaskIds =
        repository.listApprovals(tenantId, userId, "APPROVED").stream()
            .map(AgentApprovalRow::taskId)
            .collect(Collectors.toSet());
    List<AgentTaskRow> tasks = repository.listTasks(tenantId, userId, runId);
    for (AgentTaskRow task : tasks) {
      TaskState taskState = TaskState.valueOf(task.state());
      switch (taskState) {
        case SUCCEEDED, SKIPPED, CANCELLED -> {
          // Already settled; never repeated.
        }
        case FAILED -> {
          return failRun(tenantId, userId, run, task.error());
        }
        case WAITING_APPROVAL -> {
          repository.transitionRun(
              tenantId,
              userId,
              runId,
              RunState.RUNNING.name(),
              RunState.WAITING_APPROVAL.name(),
              null,
              null);
          return requireRunRow(tenantId, userId, runId);
        }
        case PENDING, RUNNING -> {
          AgentRunRow outcome =
              executeTask(tenantId, userId, run, mode, task, approvedTaskIds, executorId);
          if (outcome != null) {
            return outcome;
          }
        }
      }
      if (Thread.currentThread().isInterrupted()) {
        // Stop the walk on the restored interrupt — and return the row already in hand rather
        // than re-reading it: after restoration this thread must do no further interruptible
        // infrastructure work (a contended connection pool can refuse acquisition to a thread
        // whose interrupt flag is set). The row's state may be one step behind the task just
        // settled, which is exactly what "walk stopped, run resumable" means anyway.
        return run;
      }
    }

    // Completion is claimed, not assumed: the run is marked SUCCEEDED only when a fresh read
    // shows every task settled, and the audit event is written only if our CAS won the
    // transition — a concurrent executor finishing the same run cannot duplicate it.
    List<AgentTaskRow> settled = repository.listTasks(tenantId, userId, runId);
    boolean allSettled =
        settled.stream()
            .allMatch(
                t ->
                    TaskState.valueOf(t.state()) == TaskState.SUCCEEDED
                        || TaskState.valueOf(t.state()) == TaskState.SKIPPED
                        || TaskState.valueOf(t.state()) == TaskState.CANCELLED);
    if (allSettled) {
      int succeeded =
          (int)
              settled.stream()
                  .filter(t -> TaskState.valueOf(t.state()) == TaskState.SUCCEEDED)
                  .count();
      if (repository.transitionRun(
          tenantId,
          userId,
          runId,
          RunState.RUNNING.name(),
          RunState.SUCCEEDED.name(),
          "{\"tasksSucceeded\":" + succeeded + "}",
          null)) {
        audit.appendForTenant(
            tenantId, userId, "AGENT_RUN_SUCCEEDED", "agent_run", runId.toString(), "{}");
      }
    }
    return requireRunRow(tenantId, userId, runId);
  }

  /** Fails a run whose task failed; the audit event is written only if our CAS won. */
  private AgentRunRow failRun(UUID tenantId, UUID userId, AgentRunRow run, @Nullable String error) {
    if (repository.transitionRun(
        tenantId,
        userId,
        run.id(),
        RunState.RUNNING.name(),
        RunState.FAILED.name(),
        null,
        error == null ? "A task failed" : error)) {
      audit.appendForTenant(
          tenantId, userId, "AGENT_RUN_FAILED", "agent_run", run.id().toString(), "{}");
    }
    return requireRunRow(tenantId, userId, run.id());
  }

  /**
   * Advances one task: parks it for approval when the mode gate requires a human, or hands it to
   * the supervisor stage for execution. Returns the run row when the walk must stop (the task was
   * parked, the run failed, or another executor holds the work), or {@code null} to continue with
   * the next task.
   *
   * <p>Claims are taken as late as possible (Finding 10). A task that needs approval is claimed
   * here, so it can be parked under its claim's fence. A task that will be EXECUTED is claimed by
   * its supervisor thread, only when a tool thread is about to run it: queued assignments hold no
   * claim and need no heartbeat, so the maximum number of simultaneous claims equals the number of
   * tool threads — which is exactly what the heartbeat plane is sized for.
   */
  private @Nullable AgentRunRow executeTask(
      UUID tenantId,
      UUID userId,
      AgentRunRow run,
      RunMode mode,
      AgentTaskRow task,
      Set<UUID> approvedTaskIds,
      String executorId) {
    RiskClass risk = RiskClass.valueOf(task.riskClass());
    if (!approvedTaskIds.contains(task.id()) && ModeGate.requiresApproval(mode, risk)) {
      ClaimOutcome claim =
          repository.claimTask(tenantId, userId, run.id(), task.id(), executorId, leaseSeconds);
      if (!claim.claimed()) {
        return applyClaimVerdict(tenantId, userId, run, task, claim);
      }
      int attempt = claim.attempt();
      UUID approvalId;
      try {
        approvalId =
            repository.parkTaskForApproval(
                tenantId,
                userId,
                task.id(),
                executorId,
                attempt,
                "Tool "
                    + task.toolKey()
                    + " ("
                    + risk.name()
                    + ") requires approval in "
                    + mode.name()
                    + " mode");
      } catch (ClaimLostException claimLost) {
        // The lease was taken over between claim and park; the new owner coordinates the
        // task now. Losing quietly is correct — a duplicate approval or a 500 is not.
        return requireRunRow(tenantId, userId, run.id());
      }
      audit.appendForTenant(
          tenantId,
          userId,
          "AGENT_APPROVAL_REQUESTED",
          "agent_approval",
          approvalId.toString(),
          "{\"tool\":\"" + task.toolKey() + "\",\"riskClass\":\"" + risk.name() + "\"}");
      repository.transitionRun(
          tenantId,
          userId,
          run.id(),
          RunState.RUNNING.name(),
          RunState.WAITING_APPROVAL.name(),
          null,
          null);
      return requireRunRow(tenantId, userId, run.id());
    }
    ToolHandler tool = tools.require(task.toolKey());
    try {
      Future<InvocationOutcome> assignment;
      try {
        assignment =
            supervisorExecutor.submit(
                () -> superviseInvocation(tenantId, userId, run, task, executorId, risk, tool));
      } catch (RejectedExecutionException rejected) {
        // The bounded assignment queue is full and the task was never claimed — nothing ran.
        // Claim it only to record the failure truthfully under the fence.
        String message =
            "Tool execution capacity exhausted; invocation of " + tool.key() + " was not started";
        ClaimOutcome claim =
            repository.claimTask(tenantId, userId, run.id(), task.id(), executorId, leaseSeconds);
        if (!claim.claimed()) {
          return applyClaimVerdict(tenantId, userId, run, task, claim);
        }
        if (repository.completeTask(
            tenantId,
            userId,
            task.id(),
            executorId,
            claim.attempt(),
            TaskState.FAILED.name(),
            null,
            message)) {
          return failRun(tenantId, userId, run, message);
        }
        return requireRunRow(tenantId, userId, run.id());
      }
      InvocationOutcome outcome = awaitAssignment(assignment, tool);
      if (outcome instanceof InvocationOutcome.Succeeded) {
        return null;
      }
      if (outcome instanceof InvocationOutcome.Failed failed) {
        return failRun(tenantId, userId, run, failed.message());
      }
      if (outcome instanceof InvocationOutcome.NotClaimed notClaimed) {
        return applyClaimVerdict(tenantId, userId, run, task, notClaimed.claim());
      }
      // ClaimLost: the invocation ended but its outcome was not ours to record.
      return requireRunRow(tenantId, userId, run.id());
    } finally {
      restoreAbsorbedCallerInterrupt();
    }
  }

  /** Applies the verdict of a claim another executor won, exactly as the walk has always done. */
  private @Nullable AgentRunRow applyClaimVerdict(
      UUID tenantId, UUID userId, AgentRunRow run, AgentTaskRow task, ClaimOutcome claim) {
    switch (TaskState.valueOf(claim.taskState())) {
      case WAITING_APPROVAL -> {
        repository.transitionRun(
            tenantId,
            userId,
            run.id(),
            RunState.RUNNING.name(),
            RunState.WAITING_APPROVAL.name(),
            null,
            null);
        return requireRunRow(tenantId, userId, run.id());
      }
      case FAILED -> {
        AgentTaskRow current = reloadTask(tenantId, userId, run.id(), task.id());
        return failRun(tenantId, userId, run, current.error());
      }
      case SUCCEEDED, SKIPPED, CANCELLED -> {
        return null; // Another executor settled it; move on.
      }
      default -> {
        // RUNNING under another executor's live lease: the work is spoken for. Stop the
        // walk and report the run as it stands — never execute a second copy.
        return requireRunRow(tenantId, userId, run.id());
      }
    }
  }

  /** The outcome of one supervised assignment, reported back to the executing walk. */
  private sealed interface InvocationOutcome {
    record Succeeded() implements InvocationOutcome {}

    record Failed(String message) implements InvocationOutcome {}

    /** The invocation ended, but the claim had moved on: its outcome was not ours to record. */
    record ClaimLost() implements InvocationOutcome {}

    /** The supervisor could not claim the task; the walk applies the claim's verdict. */
    record NotClaimed(ClaimOutcome claim) implements InvocationOutcome {}
  }

  /**
   * Runs on a supervisor thread: claims the task, and — only under that fresh claim — invokes the
   * tool on a tool thread and records the outcome. Because a claim is born here, at the moment of
   * execution, the number of live claims (and therefore heartbeats) can never exceed the number of
   * supervisors, which equals the number of tool threads.
   */
  private InvocationOutcome superviseInvocation(
      UUID tenantId,
      UUID userId,
      AgentRunRow run,
      AgentTaskRow task,
      String executorId,
      RiskClass risk,
      ToolHandler tool) {
    try {
      ClaimOutcome claim =
          repository.claimTask(tenantId, userId, run.id(), task.id(), executorId, leaseSeconds);
      if (!claim.claimed()) {
        return new InvocationOutcome.NotClaimed(claim);
      }
      int attempt = claim.attempt();
      String output;
      try {
        // Resolve a task-output reference under the fresh claim, from this run's persisted
        // tasks read through the tenant-guarded repository — the read itself is the run/tenant
        // scoping, and the syntax cannot name another run or tenant. A failed resolution fails
        // this task closed below; the tool is never invoked with a substitute input. Approval
        // gating is untouched: a sensitive apply task was already parked and decided before
        // this point, with the proposal visible as the predecessor's persisted output.
        String inputJson =
            TaskOutputBinding.isReference(task.inputJson())
                ? TaskOutputBinding.resolve(
                    task.inputJson(), task.seq(), repository.listTasks(tenantId, userId, run.id()))
                : task.inputJson();
        output =
            invokeOnToolThread(tenantId, userId, run, task, inputJson, executorId, attempt, tool);
      } catch (RuntimeException e) {
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (repository.completeTask(
            tenantId,
            userId,
            task.id(),
            executorId,
            attempt,
            TaskState.FAILED.name(),
            null,
            message)) {
          return new InvocationOutcome.Failed(message);
        }
        // The claim was lost while the tool ran; its failure is not ours to record.
        return new InvocationOutcome.ClaimLost();
      }
      if (repository.completeTask(
          tenantId,
          userId,
          task.id(),
          executorId,
          attempt,
          TaskState.SUCCEEDED.name(),
          output,
          null)) {
        audit.appendForTenant(
            tenantId,
            userId,
            "AGENT_TASK_EXECUTED",
            "agent_task",
            task.id().toString(),
            "{\"tool\":\"" + task.toolKey() + "\",\"riskClass\":\"" + risk.name() + "\"}");
        return new InvocationOutcome.Succeeded();
      }
      // The claim was lost while the tool ran (lease expired, another executor took over):
      // discard our result silently. The current owner's outcome is the one that counts, and
      // the tool carried the task's stable idempotency key, so a provider-side effect can be
      // deduplicated or reconciled by key.
      return new InvocationOutcome.ClaimLost();
    } finally {
      // Supervisor threads never consume absorbed interrupts; do not leak the marker into this
      // pooled thread's next assignment.
      ABSORBED_CALLER_INTERRUPT.remove();
    }
  }

  /**
   * Waits for a supervised assignment. Interruption of this (engine) thread is absorbed exactly as
   * during the invocation itself: the supervisor owns the claim, the heartbeat and the outcome
   * recording, and all three continue regardless of this thread — the outcome is still reported
   * back here, and the interrupt status is restored by executeTask's finally once it is known.
   */
  private InvocationOutcome awaitAssignment(
      Future<InvocationOutcome> assignment, ToolHandler tool) {
    while (true) {
      try {
        return assignment.get(200, TimeUnit.MILLISECONDS);
      } catch (TimeoutException slice) {
        // Keep waiting: the supervisor is coordinating the invocation.
      } catch (InterruptedException e) {
        ABSORBED_CALLER_INTERRUPT.set(Boolean.TRUE);
      } catch (ExecutionException e) {
        Throwable cause = e.getCause();
        throw new IllegalStateException(
            "Supervised invocation of " + tool.key() + " failed unexpectedly: " + cause, cause);
      }
    }
  }

  /**
   * Set by {@link #invokeOnToolThread} and {@link #awaitAssignment} when they absorb an
   * interruption of the calling thread, consumed here: the caller's interrupt status is restored
   * only after the invocation has ended AND its outcome has been recorded. Restoring it before the
   * outcome writes is a real failure mode, not a nicety — interruptible infrastructure (a JDBC
   * connection pool waiting for a free connection, above all) can fail exactly those writes when
   * the calling thread's interrupt flag is set.
   */
  private static final ThreadLocal<Boolean> ABSORBED_CALLER_INTERRUPT =
      ThreadLocal.withInitial(() -> Boolean.FALSE);

  private static void restoreAbsorbedCallerInterrupt() {
    if (Boolean.TRUE.equals(ABSORBED_CALLER_INTERRUPT.get())) {
      ABSORBED_CALLER_INTERRUPT.remove();
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Runs one tool invocation on the bounded tool executor, holding the task's claim with a fenced
   * heartbeat for exactly as long as the invocation may be running (migration V9). The heartbeat
   * starts BEFORE the submission, so a rejected submission simply closes it with nothing running,
   * and a queued invocation's claim is renewed while it waits for a thread.
   *
   * <p>The execution budget is soft: when it expires — or the heartbeat reports the claim lost —
   * the engine requests interruption via {@link ToolRun} (never {@code Future.cancel}, which cannot
   * stop a thread and would destroy our ability to observe the real outcome) and then keeps waiting
   * until the invocation has actually ended. An outcome is recorded only for an invocation that has
   * ended; an operation that may still be running is never reported as failed-and- released. If the
   * invocation never ends, this method never returns: the task stays RUNNING under its
   * heartbeat-held claim, visible as exactly what it is — still running — and no takeover can start
   * a second copy.
   *
   * <p>Interruption of the CALLER (this engine thread) is absorbed the same way (Finding 8): the
   * tool's interruption is requested, the caller's interrupt status is recorded — deliberately NOT
   * restored yet, or every subsequent wait would throw immediately — and observing continues with
   * the heartbeat alive. {@code executeTask} restores the status only after the invocation has
   * ended AND its outcome has been recorded (see {@code ABSORBED_CALLER_INTERRUPT}); the heartbeat
   * closes only as this method leaves, which is always after the invocation's end (or before its
   * start, on saturation).
   *
   * <p>The one immediate failure is saturation: if the bounded executor rejects the submission, the
   * invocation never started, so failing the task at once is safe and truthful.
   */
  private String invokeOnToolThread(
      UUID tenantId,
      UUID userId,
      AgentRunRow run,
      AgentTaskRow task,
      String inputJson,
      String executorId,
      int attempt,
      ToolHandler tool) {
    ToolInvocation invocation =
        new ToolInvocation(run.id(), task.id(), task.idempotencyKey(), attempt, tenantId, userId);
    ToolRun call = new ToolRun(tool, invocation, inputJson, tenantId, userId);
    try (TaskClaimHeartbeat heartbeat =
        TaskClaimHeartbeat.start(
            heartbeatScheduler,
            () ->
                repository.renewTaskClaim(
                    tenantId, userId, task.id(), executorId, attempt, leaseSeconds),
            Math.max(1, leaseSeconds / 6))) {
      Future<String> future;
      try {
        future = toolExecutor.submit(call);
      } catch (RejectedExecutionException e) {
        throw new IllegalStateException(
            "Tool execution capacity exhausted; invocation of " + tool.key() + " was not started");
      }
      boolean interruptRequested = false;
      boolean timedOut = false;
      long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(executionBudgetSeconds);
      while (true) {
        try {
          return future.get(200, TimeUnit.MILLISECONDS);
        } catch (TimeoutException slice) {
          if (!interruptRequested && heartbeat.claimLost()) {
            call.requestInterrupt();
            interruptRequested = true;
          } else if (!interruptRequested && System.nanoTime() >= deadlineNanos) {
            timedOut = true;
            call.requestInterrupt();
            interruptRequested = true;
          }
          // Otherwise keep waiting: a possibly-running invocation is never abandoned.
        } catch (InterruptedException e) {
          // The caller was interrupted, not the invocation. Request the tool's interruption
          // and keep observing: abandoning the wait here would close the heartbeat and let
          // the claim expire underneath a tool that may still be running. The interrupt
          // throw cleared the caller's flag; it is deliberately NOT restored here (every
          // subsequent wait would throw immediately) but recorded — executeTask restores it
          // after the invocation has ended and its outcome has been recorded.
          ABSORBED_CALLER_INTERRUPT.set(Boolean.TRUE);
          if (!interruptRequested) {
            call.requestInterrupt();
            interruptRequested = true;
          }
        } catch (ExecutionException e) {
          Throwable cause = e.getCause();
          if (timedOut) {
            String causeMessage =
                cause == null || cause.getMessage() == null
                    ? String.valueOf(cause)
                    : cause.getMessage();
            throw new IllegalStateException(
                "Tool "
                    + tool.key()
                    + " timed out after "
                    + executionBudgetSeconds
                    + "s (interruption requested; the invocation has ended): "
                    + causeMessage,
                cause);
          }
          if (cause instanceof RuntimeException runtime) {
            throw runtime;
          }
          throw new IllegalStateException("Tool " + tool.key() + " failed: " + cause, cause);
        }
      }
    }
  }

  /**
   * Records a human decision; an approval resumes the run. Returns the run afterwards.
   *
   * <p><b>Decision authorization.</b> Two gates run before anything is recorded:
   *
   * <ul>
   *   <li><b>No self-approval.</b> The user who initiated the run may not decide its approvals —
   *       the initiator is recorded exactly on the run, so the rule is exact. This applies at every
   *       risk class.
   *   <li><b>Reviewer role for sensitive writes.</b> When the parked task's tool is {@link
   *       RiskClass#SENSITIVE_WRITE}, the decider must be an owner or admin of the tenant (the
   *       reviewer role set). Approvals for lower-risk tasks may be decided by any active member —
   *       the approval checkpoint itself is their control.
   * </ul>
   *
   * The decider's role is recorded in the audit event.
   */
  public AgentData.Run decideApproval(
      UUID tenantId,
      UUID deciderUserId,
      @Nullable String deciderRole,
      UUID approvalId,
      String decision,
      @Nullable String reason) {
    // M3.26: by-id definer read (V32), relationship-validated in the database. A foreign or
    // missing approval is absent — safe not-found, indistinguishable either way.
    AgentApprovalRow approval =
        repository
            .getApproval(tenantId, deciderUserId, approvalId)
            .orElseThrow(() -> new IllegalArgumentException("Approval not found: " + approvalId));
    AgentRunRow run = requireRunRow(tenantId, deciderUserId, approval.runId());
    if (deciderUserId.equals(run.initiatedBy())) {
      throw ApiException.forbidden(
          "SELF_APPROVAL_NOT_ALLOWED", "The user who started a run cannot decide its approvals.");
    }
    AgentTaskRow task =
        repository.listTasks(tenantId, deciderUserId, approval.runId()).stream()
            .filter(t -> t.id().equals(approval.taskId()))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("Task vanished: " + approval.taskId()));
    if (RiskClass.SENSITIVE_WRITE.name().equals(task.riskClass())) {
      ReviewerRole.require(deciderRole);
    }
    // M3.26: decision and audit event commit atomically — the audit append runs inside the
    // decision transaction, and only when the compare-and-swap actually decided. A concurrent
    // loser writes neither a second decision nor a success audit event.
    boolean decided =
        repository.decideApproval(
            tenantId,
            deciderUserId,
            approvalId,
            decision,
            reason,
            () ->
                audit.appendForTenant(
                    tenantId,
                    deciderUserId,
                    "AGENT_APPROVAL_DECIDED",
                    "agent_approval",
                    approvalId.toString(),
                    "{\"decision\":\""
                        + decision
                        + "\",\"deciderRole\":\""
                        + deciderRole
                        + "\",\"tool\":\""
                        + task.toolKey()
                        + "\",\"riskClass\":\""
                        + task.riskClass()
                        + "\"}"));
    if (!decided) {
      throw new IllegalStateException("Approval was already decided: " + approvalId);
    }
    // Either way the run leaves WAITING_APPROVAL: an approval lets execution continue; a
    // rejection makes execute() observe the FAILED task and fail the run with its reason.
    return AgentData.Run.from(executeRow(tenantId, run.initiatedBy(), approval.runId()));
  }

  /** Loads a run for the API layer, or throws if it is not visible to this tenant. */
  public AgentData.Run requireRun(UUID tenantId, UUID userId, UUID runId) {
    return AgentData.Run.from(requireRunRow(tenantId, userId, runId));
  }

  private AgentRunRow requireRunRow(UUID tenantId, UUID userId, UUID runId) {
    return repository
        .getRun(tenantId, userId, runId)
        .orElseThrow(() -> new IllegalArgumentException("Agent run not found: " + runId));
  }

  private AgentTaskRow reloadTask(UUID tenantId, UUID userId, UUID runId, UUID taskId) {
    return repository.listTasks(tenantId, userId, runId).stream()
        .filter(t -> t.id().equals(taskId))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("Task vanished: " + taskId));
  }
}
