package com.validexia.agents.application;

import java.util.List;

/**
 * An agent's planning half: turns an objective into an ordered list of tool calls. Deterministic
 * planners (the foundation) return the same plan for the same input; a future LLM-backed planner
 * implements this same interface behind the same engine, so the execution, approval and audit
 * machinery never changes when a real model arrives.
 *
 * <p><b>Inter-task dataflow.</b> Task inputs are frozen at plan time, with one explicit exception:
 * a task whose input is a task-output reference ({@link PlannedTask#fromTaskOutput(String, int)})
 * receives, at execution time, the persisted output of the earlier task it names — verbatim, from
 * the same run and tenant. That is how a proposal step feeds its apply step: {@code extract_claims}
 * at seq 1, then {@code apply_extraction} bound to seq 1's output, parked for human approval with
 * the proposal visible in the run. See {@code TaskOutputBinding} for the syntax and its validation
 * rules.
 */
public interface AgentPlanner {

  /** One planned step: which tool to call, with what JSON input. */
  record PlannedTask(String toolKey, String inputJson) {

    /**
     * A planned step whose input is the persisted output of the earlier task at {@code
     * predecessorSeq} (1-based, strictly before this task's own position in the plan), resolved by
     * the engine at execution time. The reference is the whole input — no merging or field-level
     * substitution exists — and it can only ever name a task in the same run.
     */
    public static PlannedTask fromTaskOutput(String toolKey, int predecessorSeq) {
      return new PlannedTask(
          toolKey, "{\"" + TaskOutputBinding.REFERENCE_KEY + "\":" + predecessorSeq + "}");
    }
  }

  String agentKey();

  List<PlannedTask> plan(String objective, String contextJson);
}
