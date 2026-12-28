package com.validexia;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * M3.27/M3.51 decision gate: no authoritative vendor/portfolio score exists until the founder
 * approves scoring semantics (see docs/scoring/; M3.51 proposes a model, D1-D8 unapproved). This
 * test fails if a score endpoint or score field is introduced ahead of that decision. It
 * deliberately does not forbid the word "score" in prose, disclaimers, or banned-claim key lists.
 */
class ScoringContractTest {

  private static final Set<String> FORBIDDEN_FIELD_NAMES =
      Set.of(
          "riskScore",
          "residualRisk",
          "inherentRisk",
          "portfolioHealth",
          "healthScore",
          "vendorScore",
          "overallScore",
          "riskLevel",
          "grade",
          "inherentScore",
          "residualScore",
          "evidenceConfidence",
          "confidenceScore",
          "riskBand",
          "scoreValue",
          "controlScore",
          "portfolioScore");

  private static JavaClasses classes;

  @BeforeAll
  static void importClasses() {
    classes =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.validexia");
  }

  @Test
  void noScoreEndpointExists() throws Exception {
    List<String> violations = new ArrayList<>();
    for (var javaClass : classes) {
      if (!javaClass.getPackageName().contains(".api")) {
        continue;
      }
      Class<?> type = javaClass.reflect();
      for (Method method : type.getDeclaredMethods()) {
        for (var annotation : method.getAnnotations()) {
          String annotationName = annotation.annotationType().getSimpleName();
          if (!annotationName.endsWith("Mapping")) {
            continue;
          }
          for (String attribute : List.of("value", "path")) {
            Method accessor;
            try {
              accessor = annotation.annotationType().getMethod(attribute);
            } catch (NoSuchMethodException e) {
              continue;
            }
            Object raw = accessor.invoke(annotation);
            List<String> paths =
                raw instanceof String[] array ? List.of(array) : List.of(String.valueOf(raw));
            for (String path : paths) {
              String lower = path.toLowerCase();
              if (lower.contains("score")
                  || lower.contains("scoring")
                  || lower.contains("grade")
                  || lower.contains("portfolio-health")
                  || lower.contains("evidence-confidence")) {
                violations.add(type.getName() + "#" + method.getName() + " -> " + path);
              }
            }
          }
        }
      }
    }
    assertTrue(
        violations.isEmpty(), "Score endpoints require founder-approved semantics: " + violations);
  }

  @Test
  void noAuthoritativeScoreFieldExists() {
    List<String> violations = new ArrayList<>();
    for (var javaClass : classes) {
      Class<?> type = javaClass.reflect();
      for (Field field : type.getDeclaredFields()) {
        if (FORBIDDEN_FIELD_NAMES.contains(field.getName())) {
          violations.add(type.getName() + "." + field.getName());
        }
      }
      if (type.isRecord()) {
        for (RecordComponent component : type.getRecordComponents()) {
          if (FORBIDDEN_FIELD_NAMES.contains(component.getName())) {
            violations.add(type.getName() + "." + component.getName());
          }
        }
      }
    }
    assertTrue(
        violations.isEmpty(),
        "Score fields require founder-approved semantics (docs/scoring/): " + violations);
  }
}
