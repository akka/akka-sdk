/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.ledger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A record of the ledger, as a flow read, an external id read or a ledger consumer delivers it. A
 * later SDK version can add kinds of records.
 *
 * <p>Not for user extension.
 */
public sealed interface FlowRecord
    permits InteractionRecord,
        ActivityRecord,
        GuardrailDecisionRecord,
        EvaluationRecord,
        ClassificationRecord {

  /** The id of the record in the ledger. */
  String recordId();

  /** When the record was recorded. */
  Instant timestamp();

  /**
   * The records rendered as a readable transcript, for example for an LLM judge. The transcript has
   * one block for each record, in the order of the list:
   *
   * <ul>
   *   <li>An {@link InteractionRecord} starts with a line that names the agent component id. When
   *       the interaction has a {@link TaskContext}, the line also names the instance id, the task
   *       name, the task id and the iteration number. Activity lines name the same instance id and
   *       task id. The lines of {@link InteractionRecord#transcript()} follow, with one difference:
   *       the {@code System:} line is written the first time a system message appears for an agent
   *       component id, and again only when it differs from the last one written for that agent
   *       component id.
   *   <li>An {@link ActivityRecord} is one line for each event. Each line names the agent component
   *       id and the instance id. A typed event writes its fields, and {@link
   *       ActivityRecord.Event.Other} writes its kind.
   *   <li>A {@link GuardrailDecisionRecord} is one line with the guardrail name, the agent
   *       component id, the boundary, the tool name when there is one, the decision and the
   *       explanation. When the list holds the interaction that the decision was made in, and that
   *       interaction has a {@link TaskContext}, the line also names the instance id. In a flow,
   *       the runtime records a decision while its interaction runs and the interaction when it
   *       ends, so the line comes before the block of its interaction. The line says {@code report
   *       only} when the decision did not stop the interaction because the guardrail only reports.
   *       For a {@link GuardrailDecisionRecord.Decision#FAIL} of a guardrail that does not only
   *       report, the line gives the fail mode.
   *   <li>An {@link EvaluationRecord} is left out, so a judge does not read the verdicts of other
   *       evaluators.
   *   <li>A {@link ClassificationRecord} is left out, so a judge does not read the results of other
   *       classifiers.
   * </ul>
   *
   * <p>An empty list gives an empty string.
   *
   * @param records the records to render, such as the records of every page of a flow
   * @return the transcript of the records
   */
  static String transcript(List<? extends FlowRecord> records) {
    // the last system message written for each agent component id
    Map<String, String> systemMessages = new HashMap<>();
    // the instance id of each interaction with a task context, for the guardrail lines
    Map<String, String> instanceIds = new HashMap<>();
    for (FlowRecord record : records) {
      if (record instanceof InteractionRecord interaction) {
        interaction
            .taskContext()
            .ifPresent(
                task -> instanceIds.put(interaction.interactionId(), task.agentInstanceId()));
      }
    }
    var blocks = new ArrayList<String>();
    for (FlowRecord record : records) {
      var block =
          switch (record) {
            case InteractionRecord interaction -> interactionBlock(interaction, systemMessages);
            case ActivityRecord activity -> activityBlock(activity);
            case GuardrailDecisionRecord decision -> guardrailDecisionLine(decision, instanceIds);
            case EvaluationRecord ignored -> "";
            case ClassificationRecord ignored -> "";
          };
      if (!block.isEmpty()) {
        blocks.add(block);
      }
    }
    return String.join("\n", blocks);
  }

  private static String interactionBlock(
      InteractionRecord record, Map<String, String> systemMessages) {
    var systemMessage = record.systemMessage();
    var withSystemMessage =
        systemMessage != null
            && !systemMessage.isEmpty()
            && !systemMessage.equals(systemMessages.get(record.agentComponentId()));
    if (withSystemMessage) {
      systemMessages.put(record.agentComponentId(), systemMessage);
    }
    var header = new StringBuilder("Interaction of agent ").append(record.agentComponentId());
    record
        .taskContext()
        .ifPresent(
            task ->
                header
                    .append(", instance ")
                    .append(task.agentInstanceId())
                    .append(", task ")
                    .append(task.taskName())
                    .append(" (id ")
                    .append(task.taskId())
                    .append("), iteration ")
                    .append(task.iterationNumber()));
    return header.append(":\n").append(record.transcript(withSystemMessage)).toString();
  }

  private static String activityBlock(ActivityRecord record) {
    var prefix =
        "Activity of agent "
            + record.agentComponentId()
            + ", instance "
            + record.agentInstanceId()
            + ": ";
    var sb = new StringBuilder();
    for (ActivityRecord.Event event : record.events()) {
      sb.append(prefix).append(describe(event)).append("\n");
    }
    return sb.toString();
  }

  private static String describe(ActivityRecord.Event event) {
    return switch (event) {
      case ActivityRecord.Event.TaskAssigned e -> "task " + e.taskId() + " assigned";
      case ActivityRecord.Event.TaskStarted e ->
          "task "
              + e.taskId()
              + " started with at most "
              + iterations(e.maxIterations())
              + withText(e.taskDescription());
      case ActivityRecord.Event.TaskCompleted e ->
          "task " + e.taskId() + " completed after " + iterations(e.iterationsUsed());
      case ActivityRecord.Event.TaskFailed e ->
          "task "
              + e.taskId()
              + " failed after "
              + iterations(e.iterationsUsed())
              + withText(e.reason());
      case ActivityRecord.Event.TaskCancelled e ->
          "task "
              + e.taskId()
              + " cancelled after "
              + iterations(e.iterationsUsed())
              + withText(e.reason());
      case ActivityRecord.Event.TaskResultRejected e ->
          "result of task "
              + e.taskId()
              + " rejected after "
              + iterations(e.iterationsUsed())
              + withText(e.reason());
      case ActivityRecord.Event.IterationFailed e ->
          e.iterationNumber().map(number -> "iteration " + number).orElse("iteration")
              + e.taskId().map(taskId -> " of task " + taskId).orElse("")
              + " failed"
              + withText(e.reason());
      case ActivityRecord.Event.DelegationStarted e -> delegationStarted(e);
      case ActivityRecord.Event.DelegationResolved e ->
          "delegations resolved, "
              + e.succeeded()
              + " succeeded"
              + withList(e.succeededSubtaskIds(), " ")
              + ", "
              + e.failed()
              + " failed"
              + withList(e.failedSubtaskIds(), " ");
      case ActivityRecord.Event.HandoffStarted e ->
          "task " + e.taskId() + " handed off to " + e.targetComponentId();
      case ActivityRecord.Event.HandoffReceived e ->
          "received task "
              + e.taskId()
              + " in a handoff"
              + (e.sourceComponentId().isEmpty()
                  ? ""
                  : " from " + agent(e.sourceComponentId(), e.sourceInstanceId()));
      case ActivityRecord.Event.Other e -> "event " + e.kind();
    };
  }

  private static String delegationStarted(ActivityRecord.Event.DelegationStarted event) {
    var workers = new ArrayList<String>();
    for (int i = 0; i < event.workerComponentIds().size(); i++) {
      var instanceId = i < event.workerInstanceIds().size() ? event.workerInstanceIds().get(i) : "";
      workers.add(agent(event.workerComponentIds().get(i), instanceId));
    }
    // a worker that is a request-based agent has an empty instance id and no subtask
    return "started "
        + event.delegationCount()
        + (event.delegationCount() == 1 ? " delegation" : " delegations")
        + withList(workers, " to ")
        + withList(event.subtaskIds(), ", subtasks ");
  }

  private static String guardrailDecisionLine(
      GuardrailDecisionRecord record, Map<String, String> instanceIds) {
    var sb =
        new StringBuilder("Guardrail ")
            .append(record.name())
            .append(" for agent ")
            .append(record.agentComponentId());
    var instanceId = instanceIds.get(record.interactionId());
    if (instanceId != null) {
      sb.append(", instance ").append(instanceId);
    }
    sb.append(", boundary ").append(record.boundary());
    record.toolCall().ifPresent(toolCall -> sb.append(", tool ").append(toolCall.toolName()));
    sb.append(", decision ").append(record.decision());
    // the fail mode has no effect for a guardrail that only reports
    if (record.reportOnly()) {
      sb.append(", report only");
    } else if (record.decision() == GuardrailDecisionRecord.Decision.FAIL) {
      sb.append(", fail mode ").append(record.failMode());
    }
    return sb.append(withText(record.explanation())).append("\n").toString();
  }

  private static String agent(String componentId, String instanceId) {
    return instanceId.isEmpty() ? componentId : componentId + " (" + instanceId + ")";
  }

  private static String iterations(int count) {
    return count == 1 ? "1 iteration" : count + " iterations";
  }

  private static String withText(String text) {
    return text == null || text.isEmpty() ? "" : ": " + text;
  }

  private static String withList(List<String> items, String prefix) {
    return items.isEmpty() ? "" : prefix + items;
  }
}
