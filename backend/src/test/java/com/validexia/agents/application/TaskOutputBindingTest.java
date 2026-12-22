package com.validexia.agents.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.agents.infrastructure.AgentsRepository.AgentTaskRow;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The task-output reference contract: whole-input only, strictly backwards, same run by
 * construction, fail closed on anything else. Pure unit tests — the engine integration (claim,
 * approval, retry) is covered in {@code AgentPlanLifecycleTest}.
 */
class TaskOutputBindingTest {

  private static AgentTaskRow task(int seq, String state, String outputJson) {
    return new AgentTaskRow(
        UUID.randomUUID(),
        seq,
        "test.propose",
        "READ",
        state,
        "{}",
        outputJson,
        null,
        1,
        "run:" + seq);
  }

  @Test
  void resolvesThePredecessorOutputVerbatim() {
    String proposal = "{\"assessmentId\":\"a\",\"claims\":[{\"questionText\":\"q\"}]}";
    List<AgentTaskRow> tasks = List.of(task(1, "SUCCEEDED", proposal), task(2, "PENDING", null));
    assertEquals(proposal, TaskOutputBinding.resolve("{\"$taskOutput\":1}", 2, tasks));
    assertTrue(TaskOutputBinding.isReference("{\"$taskOutput\":1}"));
  }

  @Test
  void literalInputsPassThroughUnchanged() {
    assertEquals(
        "{\"assessmentId\":\"a\"}",
        TaskOutputBinding.resolve("{\"assessmentId\":\"a\"}", 2, List.of()));
    TaskOutputBinding.validatePlanInput("{\"assessmentId\":\"a\"}", 2);
    // A literal string value that merely mentions the key is data, not a reference.
    TaskOutputBinding.validatePlanInput("{\"note\":\"$taskOutput\"}", 2);
  }

  @Test
  void missingPredecessorFailsClosed() {
    assertThrows(
        IllegalStateException.class,
        () ->
            TaskOutputBinding.resolve("{\"$taskOutput\":1}", 2, List.of(task(2, "PENDING", null))));
  }

  @Test
  void failedOrUnfinishedPredecessorFailsClosed() {
    for (String state : List.of("FAILED", "PENDING", "RUNNING", "WAITING_APPROVAL", "SKIPPED")) {
      assertThrows(
          IllegalStateException.class,
          () ->
              TaskOutputBinding.resolve(
                  "{\"$taskOutput\":1}", 2, List.of(task(1, state, "{\"x\":1}"))),
          state);
    }
  }

  @Test
  void malformedPredecessorOutputFailsClosed() {
    for (String output : List.of("null", "[1,2]", "\"text\"", "42")) {
      assertThrows(
          IllegalStateException.class,
          () ->
              TaskOutputBinding.resolve(
                  "{\"$taskOutput\":1}", 2, List.of(task(1, "SUCCEEDED", output))),
          output);
    }
    assertThrows(
        IllegalStateException.class,
        () ->
            TaskOutputBinding.resolve(
                "{\"$taskOutput\":1}", 2, List.of(task(1, "SUCCEEDED", null))));
  }

  @Test
  void substitutionShapesAreRejected() {
    // Extra members — including a smuggled run/tenant id — are not a reference.
    assertThrows(
        IllegalArgumentException.class,
        () -> TaskOutputBinding.validatePlanInput("{\"$taskOutput\":1,\"runId\":\"x\"}", 2));
    assertThrows(
        IllegalArgumentException.class,
        () -> TaskOutputBinding.validatePlanInput("{\"$taskOutput\":1,\"tenantId\":\"x\"}", 2));
    // Nested references (field-level substitution) do not exist.
    assertThrows(
        IllegalArgumentException.class,
        () -> TaskOutputBinding.validatePlanInput("{\"proposal\":{\"$taskOutput\":1}}", 2));
    assertThrows(
        IllegalArgumentException.class,
        () -> TaskOutputBinding.validatePlanInput("[{\"$taskOutput\":1}]", 2));
    // Non-integer seq.
    assertThrows(
        IllegalArgumentException.class,
        () -> TaskOutputBinding.validatePlanInput("{\"$taskOutput\":\"1\"}", 2));
    assertThrows(
        IllegalArgumentException.class,
        () -> TaskOutputBinding.validatePlanInput("{\"$taskOutput\":1.5}", 2));
  }

  @Test
  void selfAndForwardReferencesAreRejectedAtPlanTime() {
    assertThrows(
        IllegalArgumentException.class,
        () -> TaskOutputBinding.validatePlanInput("{\"$taskOutput\":1}", 1));
    assertThrows(
        IllegalArgumentException.class,
        () -> TaskOutputBinding.validatePlanInput("{\"$taskOutput\":2}", 2));
    assertThrows(
        IllegalArgumentException.class,
        () -> TaskOutputBinding.validatePlanInput("{\"$taskOutput\":3}", 2));
    assertThrows(
        IllegalArgumentException.class,
        () -> TaskOutputBinding.validatePlanInput("{\"$taskOutput\":0}", 2));
    assertThrows(
        IllegalArgumentException.class,
        () -> TaskOutputBinding.validatePlanInput("{\"$taskOutput\":-1}", 2));
    // A valid backwards reference passes.
    TaskOutputBinding.validatePlanInput("{\"$taskOutput\":1}", 2);
    TaskOutputBinding.validatePlanInput("{\"$taskOutput\":2}", 3);
  }
}
