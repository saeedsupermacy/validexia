package com.validexia.assessments.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.validexia.agents.application.AgentPlanner.PlannedTask;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The assessment.review planner emits proposal -> apply chains bound by task-output reference,
 * rebuilding the proposal input from validated context fields only.
 */
class AssessmentAgentTest {

  private final AssessmentAgent agent = new AssessmentAgent();
  private final UUID assessmentId = UUID.randomUUID();
  private final UUID documentId = UUID.randomUUID();

  @Test
  void extractPlanBindsApplyToTheProposalOutput() {
    List<PlannedTask> plan =
        agent.plan(
            "Extract claims",
            "{\"operation\":\"extract\",\"assessmentId\":\""
                + assessmentId
                + "\",\"answers\":[{\"questionText\":\"ISO?\",\"answerText\":\"Yes\"}]}");
    assertEquals(2, plan.size());
    assertEquals("assessment.extract_claims", plan.get(0).toolKey());
    assertTrue(plan.get(0).inputJson().contains(assessmentId.toString()));
    assertTrue(plan.get(0).inputJson().contains("\"questionText\":\"ISO?\""));
    assertEquals("assessment.apply_extraction", plan.get(1).toolKey());
    assertEquals("{\"$taskOutput\":1}", plan.get(1).inputJson());
  }

  @Test
  void comparePlanBindsApplyToTheProposalOutput() {
    List<PlannedTask> plan =
        agent.plan(
            "Compare claims",
            "{\"operation\":\"compare\",\"assessmentId\":\""
                + assessmentId
                + "\",\"passages\":[{\"documentId\":\""
                + documentId
                + "\",\"pageNumber\":2}]}");
    assertEquals("assessment.compare_claims", plan.get(0).toolKey());
    assertTrue(plan.get(0).inputJson().contains(documentId.toString()));
    assertTrue(plan.get(0).inputJson().contains("\"pageNumber\":2"));
    assertEquals("assessment.apply_comparison", plan.get(1).toolKey());
    assertEquals("{\"$taskOutput\":1}", plan.get(1).inputJson());
  }

  @Test
  void unknownContextMembersAreDroppedNotForwarded() {
    List<PlannedTask> plan =
        agent.plan(
            "Extract",
            "{\"operation\":\"extract\",\"assessmentId\":\""
                + assessmentId
                + "\",\"answers\":[{\"questionText\":\"q\",\"answerText\":\"a\",\"quote\":\"smuggled\"}],"
                + "\"provider\":\"forged\"}");
    assertFalse(plan.get(0).inputJson().contains("smuggled"));
    assertFalse(plan.get(0).inputJson().contains("forged"));
  }

  @Test
  void malformedContextsFailAtPlanTime() {
    assertThrows(IllegalArgumentException.class, () -> agent.plan("x", "{}"));
    assertThrows(IllegalArgumentException.class, () -> agent.plan("x", null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            agent.plan(
                "x", "{\"operation\":\"delete\",\"assessmentId\":\"" + assessmentId + "\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> agent.plan("x", "{\"operation\":\"extract\",\"assessmentId\":\"not-a-uuid\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            agent.plan(
                "x",
                "{\"operation\":\"extract\",\"assessmentId\":\""
                    + assessmentId
                    + "\",\"answers\":[]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            agent.plan(
                "x",
                "{\"operation\":\"compare\",\"assessmentId\":\""
                    + assessmentId
                    + "\",\"passages\":[{\"documentId\":\""
                    + documentId
                    + "\",\"pageNumber\":0}]}"));
    // Beyond the int range: rejected, never truncated to a valid page (4294967297 -> 1).
    assertThrows(
        IllegalArgumentException.class,
        () ->
            agent.plan(
                "x",
                "{\"operation\":\"compare\",\"assessmentId\":\""
                    + assessmentId
                    + "\",\"passages\":[{\"documentId\":\""
                    + documentId
                    + "\",\"pageNumber\":4294967297}]}"));
  }
}
