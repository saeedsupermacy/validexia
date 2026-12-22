package com.validexia.agents.application;

import com.validexia.agents.infrastructure.AgentsRepository.AgentTaskRow;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The one inter-task dataflow mechanism: an explicit, typed reference from a planned task to the
 * persisted output of an earlier task in the same run.
 *
 * <p><b>Syntax.</b> A task input that is exactly {@code {"$taskOutput": <seq>}} — a sole-member
 * JSON object whose value is the 1-based sequence number of an earlier task in the same plan —
 * means "this task's input is that task's output, verbatim". Planners emit it through {@link
 * AgentPlanner.PlannedTask#fromTaskOutput(String, int)} rather than hand-writing the JSON.
 *
 * <p><b>Why whole-input only.</b> The reference must be the entire input, never a nested field: a
 * later task either consumes an earlier output exactly as produced or it does not consume it at
 * all. There is no field-level substitution, merging or templating, so a plan cannot splice pieces
 * of one proposal into another payload, and the human approving a sensitive apply step reviews
 * precisely the bytes the proposal step produced (visible as that task's persisted output in the
 * same run).
 *
 * <p><b>Scope.</b> The syntax carries no run id and no tenant id, so there is nothing to forge:
 * resolution reads only the current run's tasks through the tenant-guarded repository, under the
 * run's own tenant. A reference naming another run or tenant is not expressible; extra members (for
 * example a smuggled {@code runId}) make the reference malformed and are rejected.
 *
 * <p><b>Validation.</b> References are checked twice. At plan time ({@link #validatePlanInput}) the
 * engine rejects a malformed reference, a reference to the task itself or a later task, and any
 * {@code $taskOutput} key appearing anywhere other than as the sole root member — before anything
 * is persisted. At execution time ({@link #resolve}) the referenced task must exist in this run, be
 * {@code SUCCEEDED}, and hold a JSON-object output; anything else fails the consuming task closed,
 * with the tool never invoked. Resolution happens fresh on every attempt from persisted state, so
 * retries and lease takeovers resolve the identical bytes.
 */
final class TaskOutputBinding {

  static final String REFERENCE_KEY = "$taskOutput";

  private static final ObjectMapper JSON = new ObjectMapper();

  private TaskOutputBinding() {}

  /** True when the input is a task-output reference (sole root member {@code $taskOutput}). */
  static boolean isReference(String inputJson) {
    JsonNode root = parseOrNull(inputJson);
    return root != null && root.isObject() && root.size() == 1 && root.has(REFERENCE_KEY);
  }

  /**
   * Plan-time validation for the task that will sit at {@code seq} (1-based) in the plan. Inputs
   * without any {@code $taskOutput} key pass untouched — ordinary literal inputs are unchanged. A
   * reference must be well-formed and point strictly backwards.
   */
  static void validatePlanInput(String inputJson, int seq) {
    JsonNode root = parseOrNull(inputJson);
    if (root == null) {
      // Not parseable JSON: the persistence layer (jsonb) rejects it exactly as before; the
      // binding layer adds no second opinion about literal inputs.
      return;
    }
    if (!containsReferenceKey(root)) {
      return;
    }
    int referenced = referenceSeq(root);
    if (referenced < 1 || referenced >= seq) {
      throw new IllegalArgumentException(
          "task output reference at seq "
              + seq
              + " must name an earlier task in the same plan, got seq "
              + referenced);
    }
  }

  /**
   * Execution-time resolution. Returns the input to invoke the tool with: the literal input
   * unchanged when it is not a reference, otherwise the referenced task's persisted output
   * verbatim. {@code runTasks} must be the current run's tasks as read through the tenant-guarded
   * repository — that read is the tenant/run scoping.
   */
  static String resolve(String inputJson, int seq, List<AgentTaskRow> runTasks) {
    JsonNode root = parseOrNull(inputJson);
    if (root == null || !containsReferenceKey(root)) {
      return inputJson;
    }
    int referenced = referenceSeq(root);
    if (referenced < 1 || referenced >= seq) {
      throw new IllegalStateException(
          "task output reference at seq "
              + seq
              + " must name an earlier task in the same run, got seq "
              + referenced);
    }
    AgentTaskRow predecessor =
        runTasks.stream()
            .filter(task -> task.seq() == referenced)
            .findFirst()
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "task output reference names seq "
                            + referenced
                            + ", which does not exist in this run"));
    if (!"SUCCEEDED".equals(predecessor.state())) {
      throw new IllegalStateException(
          "task output reference names seq "
              + referenced
              + " ("
              + predecessor.toolKey()
              + "), which is "
              + predecessor.state()
              + ", not SUCCEEDED; refusing to substitute anything else");
    }
    String output = predecessor.outputJson();
    JsonNode parsed = output == null ? null : parseOrNull(output);
    if (parsed == null || !parsed.isObject()) {
      throw new IllegalStateException(
          "task output at seq "
              + referenced
              + " ("
              + predecessor.toolKey()
              + ") is not a JSON object; refusing to pass it on");
    }
    return Objects.requireNonNull(output);
  }

  /** Extracts the referenced seq, rejecting every malformed shape. */
  private static int referenceSeq(JsonNode root) {
    if (!root.isObject() || root.size() != 1 || !root.has(REFERENCE_KEY)) {
      throw new IllegalArgumentException(
          "a task output reference must be the whole task input, exactly {\""
              + REFERENCE_KEY
              + "\": <seq>}, with no other members");
    }
    JsonNode value = root.get(REFERENCE_KEY);
    if (value == null || !value.isIntegralNumber()) {
      throw new IllegalArgumentException(
          "task output reference seq must be an integer, got: " + value);
    }
    long seq = value.asLong();
    if (seq < Integer.MIN_VALUE || seq > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("task output reference seq is out of range: " + seq);
    }
    return (int) seq;
  }

  private static boolean containsReferenceKey(JsonNode node) {
    if (node.isObject()) {
      if (node.has(REFERENCE_KEY)) {
        return true;
      }
      for (JsonNode child : node) {
        if (containsReferenceKey(child)) {
          return true;
        }
      }
    } else if (node.isArray()) {
      for (JsonNode child : node) {
        if (containsReferenceKey(child)) {
          return true;
        }
      }
    }
    return false;
  }

  private static @Nullable JsonNode parseOrNull(String json) {
    if (json == null) {
      return null;
    }
    try {
      return JSON.readTree(json);
    } catch (RuntimeException e) {
      return null;
    }
  }
}
