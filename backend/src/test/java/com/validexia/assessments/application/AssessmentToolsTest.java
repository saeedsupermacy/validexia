package com.validexia.assessments.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import com.validexia.agents.application.DefinedTool;
import com.validexia.agents.application.ToolHandler;
import com.validexia.agents.domain.RiskClass;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * The proposal/apply risk-class contract for the assessment tools: the two analysis tools are READ
 * proposals that persist nothing; every tool that persists is SENSITIVE_WRITE, so ModeGate parks it
 * for a human decision in every autonomy mode.
 */
class AssessmentToolsTest {

  private final AssessmentTools tools =
      new AssessmentTools(mock(AssessmentService.class), JsonMapper.builder().build());

  @Test
  void analysisToolsAreReadProposals() {
    assertTool(tools.assessmentExtractClaims(), "assessment.extract_claims", RiskClass.READ);
    assertTool(tools.assessmentCompareClaims(), "assessment.compare_claims", RiskClass.READ);
  }

  @Test
  void persistingToolsAreSensitiveWrites() {
    assertTool(
        tools.assessmentApplyExtraction(),
        "assessment.apply_extraction",
        RiskClass.SENSITIVE_WRITE);
    assertTool(
        tools.assessmentApplyComparison(),
        "assessment.apply_comparison",
        RiskClass.SENSITIVE_WRITE);
    assertTool(
        tools.assessmentCreateFinding(), "assessment.create_finding", RiskClass.SENSITIVE_WRITE);
  }

  private static void assertTool(ToolHandler handler, String key, RiskClass riskClass) {
    DefinedTool tool = (DefinedTool) handler;
    assertEquals(key, tool.key());
    assertEquals(riskClass, tool.riskClass());
  }
}
