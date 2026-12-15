/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import akka.javasdk.evaluation.Evaluation;
import akka.javasdk.ledger.ActivityRecord;
import akka.javasdk.ledger.ClassificationRecord;
import akka.javasdk.ledger.EvaluationRecord;
import akka.javasdk.ledger.FlowPage;
import akka.javasdk.ledger.FlowRecord;
import akka.javasdk.ledger.GuardrailDecisionRecord;
import akka.javasdk.ledger.InteractionMetadata;
import akka.javasdk.ledger.InteractionRecord;
import akka.javasdk.ledger.ModelConfig;
import akka.javasdk.testkit.TestLedgerClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

public class TestLedgerClientTest {

  private static InteractionRecord interaction(
      String id, String agentId, String sessionId, Instant timestamp) {
    return interaction(id, agentId, sessionId, Optional.empty(), timestamp);
  }

  private static InteractionRecord interaction(
      String id, String agentId, String sessionId, Optional<String> flowId, Instant timestamp) {
    var metadata =
        new InteractionMetadata(
            new ModelConfig("test", "test", "", -1.0, -1.0, -1, -1),
            Map.of(),
            timestamp,
            timestamp,
            InteractionMetadata.FinishReason.STOP);
    return new InteractionRecord(
        id,
        sessionId,
        agentId,
        flowId,
        metadata,
        "",
        List.of(),
        List.of(),
        List.of(),
        Optional.empty(),
        Optional.empty(),
        timestamp);
  }

  private static EvaluationRecord workflowEvaluation(
      String id, String workflowId, Instant timestamp) {
    return new EvaluationRecord(
        id,
        "order-evaluator",
        Optional.empty(),
        EvaluationRecord.Trigger.MANUAL,
        new EvaluationRecord.Subject.Workflow(workflowId, "order-workflow"),
        Map.of("interactionIds", "i1,i2"),
        new EvaluationRecord.Outcome.Verdict(Evaluation.passed("ok")),
        timestamp,
        Optional.empty());
  }

  private static EvaluationRecord interactionEvaluation(
      String id, String interactionId, Instant timestamp) {
    return interactionEvaluation(id, interactionId, Optional.empty(), timestamp);
  }

  private static EvaluationRecord interactionEvaluation(
      String id, String interactionId, Optional<String> flowId, Instant timestamp) {
    return new EvaluationRecord(
        id,
        "quality-evaluator",
        Optional.empty(),
        EvaluationRecord.Trigger.ON_INTERACTION,
        new EvaluationRecord.Subject.Interaction(interactionId, "support-agent"),
        Map.of(),
        new EvaluationRecord.Outcome.Verdict(Evaluation.passed("ok")),
        timestamp,
        flowId);
  }

  private static GuardrailDecisionRecord decision(
      String id, String interactionId, String sessionId, Instant timestamp) {
    return decision(id, interactionId, sessionId, Optional.empty(), timestamp);
  }

  private static GuardrailDecisionRecord decision(
      String id,
      String interactionId,
      String sessionId,
      Optional<String> flowId,
      Instant timestamp) {
    return new GuardrailDecisionRecord(
        id,
        "support-agent",
        interactionId,
        sessionId,
        flowId,
        "no-refunds",
        Optional.empty(),
        "policy",
        GuardrailDecisionRecord.Boundary.BEFORE_MODEL_CALL,
        GuardrailDecisionRecord.Decision.ALLOW,
        "",
        false,
        GuardrailDecisionRecord.FailMode.FAIL_CLOSED,
        Duration.ZERO,
        Optional.empty(),
        timestamp);
  }

  private static ActivityRecord activity(String id, String flowId, Instant timestamp) {
    return new ActivityRecord(
        id,
        "coordinator-agent",
        "coordinator-1",
        flowId,
        List.of(new ActivityRecord.Event.TaskAssigned("task-1")),
        timestamp);
  }

  private static ClassificationRecord classification(
      String id, Optional<String> flowId, Instant timestamp) {
    return new ClassificationRecord(
        id,
        "sentiment-classifier",
        Optional.of(0.9),
        Optional.of("positive"),
        Optional.of(0.8),
        Map.of(),
        flowId,
        Optional.empty(),
        timestamp);
  }

  @Test
  public void listsTheInteractionsOfAnAgentInASessionNewestFirst() {
    var first = interaction("i1", "support-agent", "session-1", Instant.ofEpochSecond(1));
    var second = interaction("i2", "support-agent", "session-1", Instant.ofEpochSecond(2));
    var ledger =
        TestLedgerClient.create()
            .seed(first)
            .seed(second)
            .seed(interaction("i3", "support-agent", "session-2", Instant.ofEpochSecond(3)))
            .seed(interaction("i4", "other-agent", "session-1", Instant.ofEpochSecond(4)));

    assertEquals(List.of(second, first), ledger.getInteractions("support-agent", "session-1"));
    assertTrue(ledger.getInteractions("support-agent", "session-3").isEmpty());
  }

  @Test
  public void listsTheEvaluationsOfAWorkflowRunNewestFirst() {
    var first = workflowEvaluation("e1", "workflow-1", Instant.ofEpochSecond(1));
    var second = workflowEvaluation("e2", "workflow-1", Instant.ofEpochSecond(2));
    var ofInteraction = interactionEvaluation("e3", "interaction-1", Instant.ofEpochSecond(3));
    var ledger =
        TestLedgerClient.create()
            .seed(first)
            .seed(second)
            .seed(workflowEvaluation("e4", "workflow-2", Instant.ofEpochSecond(4)))
            .seed(ofInteraction);

    assertEquals(
        List.of(second, first), ledger.getWorkflowEvaluations("order-workflow", "workflow-1"));
    assertTrue(ledger.getWorkflowEvaluations("other-workflow", "workflow-1").isEmpty());
    assertEquals(List.of(ofInteraction), ledger.getEvaluations("interaction-1"));
  }

  @Test
  public void listsTheGuardrailDecisionsOfAnInteractionNewestFirst() {
    var first = decision("g1", "interaction-1", "session-1", Instant.ofEpochSecond(1));
    var second = decision("g2", "interaction-1", "session-1", Instant.ofEpochSecond(2));
    var ledger =
        TestLedgerClient.create()
            .seed(first)
            .seed(second)
            .seed(decision("g3", "interaction-2", "session-1", Instant.ofEpochSecond(3)));

    assertEquals(List.of(second, first), ledger.getGuardrailDecisions("interaction-1"));
    assertTrue(ledger.getGuardrailDecisions("interaction-3").isEmpty());
  }

  @Test
  public void readsTheRecordsOfAFlowInTheOrderTheyWereSeeded() {
    var flow = Optional.of("flow-1");
    var otherFlow = Optional.of("flow-2");
    var decision = decision("g1", "i1", "c1", flow, Instant.ofEpochSecond(3));
    var interaction = interaction("i1", "coordinator-agent", "c1", flow, Instant.ofEpochSecond(1));
    var activity = activity("a1", "flow-1", Instant.ofEpochSecond(2));
    var evaluation = interactionEvaluation("e1", "i1", Instant.ofEpochSecond(4));
    var ledger =
        TestLedgerClient.create()
            .seed(decision)
            .seed(interaction)
            .seed(activity)
            .seed(evaluation)
            .seed(interaction("i2", "coordinator-agent", "c2", otherFlow, Instant.ofEpochSecond(1)))
            .seed(activity("a2", "flow-2", Instant.ofEpochSecond(2)))
            .seed(decision("g2", "i2", "c2", otherFlow, Instant.ofEpochSecond(3)))
            .seed(interactionEvaluation("e2", "i2", Instant.ofEpochSecond(4)))
            .seed(interaction("i3", "support-agent", "s1", Instant.ofEpochSecond(1)))
            .seed(interactionEvaluation("e3", "i3", Instant.ofEpochSecond(4)));

    var page = ledger.getFlowRecords("flow-1");

    assertEquals(List.of(decision, interaction, activity, evaluation), page.records());
    assertFalse(page.hasMore());
    assertEquals(page, ledger.getFlowRecordsAsync("flow-1").toCompletableFuture().join());
    assertEquals(new FlowPage(List.of(), 0, false), ledger.getFlowRecords("flow-3"));
  }

  @Test
  public void readsAnEvaluationInTheFlowOfItsInteraction() {
    var interaction =
        interaction(
            "i1", "coordinator-agent", "c1", Optional.of("flow-1"), Instant.ofEpochSecond(1));
    var evaluation = interactionEvaluation("e1", "i1", Instant.ofEpochSecond(2));
    var ledger =
        TestLedgerClient.create()
            .seed(interaction)
            .seed(evaluation)
            .seed(interactionEvaluation("e2", "unknown-interaction", Instant.ofEpochSecond(3)));

    assertEquals(List.of(interaction, evaluation), ledger.getFlowRecords("flow-1").records());
  }

  @Test
  public void readsAnEvaluationByItsFlowIdWithoutItsInteraction() {
    var interaction =
        interaction(
            "i1", "coordinator-agent", "c1", Optional.of("flow-1"), Instant.ofEpochSecond(1));
    var evaluation =
        interactionEvaluation(
            "e1", "unseeded-interaction", Optional.of("flow-1"), Instant.ofEpochSecond(2));
    var ledger =
        TestLedgerClient.create()
            .seed(interaction)
            .seed(evaluation)
            .seed(
                interactionEvaluation("e2", "i1", Optional.of("flow-2"), Instant.ofEpochSecond(3)));

    assertEquals(List.of(interaction, evaluation), ledger.getFlowRecords("flow-1").records());
  }

  @Test
  public void leavesAnEvaluationOfAWorkflowRunOutOfAFlow() {
    var interaction =
        interaction(
            "i1", "coordinator-agent", "c1", Optional.of("flow-1"), Instant.ofEpochSecond(1));
    var evaluation = interactionEvaluation("e1", "i1", Instant.ofEpochSecond(2));
    var ledger =
        TestLedgerClient.create()
            .seed(interaction)
            .seed(workflowEvaluation("e2", "workflow-1", Instant.ofEpochSecond(3)))
            .seed(evaluation);

    assertEquals(List.of(interaction, evaluation), ledger.getFlowRecords("flow-1").records());
  }

  @Test
  public void flowRecordsIncludeSeededClassifications() {
    var flow = Optional.of("flow-1");
    var classification = classification("c1", flow, Instant.ofEpochSecond(1));
    var interaction = interaction("i1", "coordinator-agent", "s1", flow, Instant.ofEpochSecond(2));
    var ledger =
        TestLedgerClient.create()
            .seed(classification)
            .seed(interaction)
            .seed(classification("c2", Optional.empty(), Instant.ofEpochSecond(3)));

    assertEquals(List.of(classification, interaction), ledger.getFlowRecords("flow-1").records());
  }

  @Test
  public void readsTheRecordsOfAFlowInPagesOf100() {
    var ledger = TestLedgerClient.create();
    var seeded = new ArrayList<FlowRecord>();
    for (int i = 0; i < 101; i++) {
      var activity = activity("a" + i, "flow-1", Instant.ofEpochSecond(i));
      seeded.add(activity);
      ledger.seed(activity);
    }

    FlowPage first = ledger.getFlowRecords("flow-1");
    assertEquals(seeded.subList(0, 100), first.records());
    assertEquals(101L, first.nextPosition());
    assertTrue(first.hasMore());

    FlowPage second = ledger.getFlowRecords("flow-1", first.nextPosition());
    assertEquals(List.of(seeded.get(100)), second.records());
    assertEquals(102L, second.nextPosition());
    assertFalse(second.hasMore());
  }

  @Test
  public void readsTheRecordsRecordedAfterTheLastPageFromItsNextPosition() {
    var first = activity("a1", "flow-1", Instant.ofEpochSecond(1));
    var ledger = TestLedgerClient.create().seed(first);
    FlowPage last = ledger.getFlowRecords("flow-1");
    assertEquals(List.of(first), last.records());
    assertFalse(last.hasMore());

    FlowPage caughtUp = ledger.getFlowRecords("flow-1", last.nextPosition());
    assertEquals(new FlowPage(List.of(), last.nextPosition(), false), caughtUp);

    var second = activity("a2", "flow-1", Instant.ofEpochSecond(2));
    ledger.seed(second);
    FlowPage continued = ledger.getFlowRecords("flow-1", last.nextPosition());
    assertEquals(List.of(second), continued.records());
    assertFalse(continued.hasMore());
  }

  @Test
  public void readsARecordSeededAfterAReadFromTheNextPositionWhateverItsTimestamp() {
    var first = activity("a1", "flow-1", Instant.ofEpochSecond(10));
    var ledger = TestLedgerClient.create().seed(first);
    FlowPage page = ledger.getFlowRecords("flow-1");
    assertEquals(List.of(first), page.records());

    var older = activity("a2", "flow-1", Instant.ofEpochSecond(5));
    ledger.seed(older);

    assertEquals(List.of(older), ledger.getFlowRecords("flow-1", page.nextPosition()).records());
    assertEquals(List.of(first, older), ledger.getFlowRecords("flow-1").records());
  }

  @Test
  public void rejectsAnEmptyFlowIdOrANegativePosition() {
    var ledger = TestLedgerClient.create().seed(activity("a1", "flow-1", Instant.ofEpochSecond(1)));

    assertThrows(IllegalArgumentException.class, () -> ledger.getFlowRecords(""));
    assertThrows(IllegalArgumentException.class, () -> ledger.getFlowRecords("", 1));
    assertThrows(IllegalArgumentException.class, () -> ledger.getFlowRecords("flow-1", -1));
    var async =
        assertThrows(
            CompletionException.class,
            () -> ledger.getFlowRecordsAsync("").toCompletableFuture().join());
    assertTrue(async.getCause() instanceof IllegalArgumentException);
    var asyncNegative =
        assertThrows(
            CompletionException.class,
            () -> ledger.getFlowRecordsAsync("flow-1", -1).toCompletableFuture().join());
    assertTrue(asyncNegative.getCause() instanceof IllegalArgumentException);
  }

  @Test
  public void listsTheRecordsOfAnExternalIdNewestFirst() {
    var t0 = Instant.parse("2026-01-01T00:00:00Z");
    var interaction = interaction("interaction-1", "support-agent", "session-1", t0);
    var decision = decision("decision-1", "interaction-1", "session-1", t0.plusSeconds(1));
    var activity = activity("activity-1", "flow-1", t0.plusSeconds(2));
    var ledger =
        TestLedgerClient.create()
            .seed("call-1", interaction)
            .seed("call-1", decision)
            .seed("call-1", activity)
            .seed("call-2", interaction("interaction-2", "support-agent", "session-2", t0))
            .seed(interaction("interaction-3", "support-agent", "session-3", t0));

    assertEquals(List.of(activity, decision, interaction), ledger.getExternalIdRecords("call-1"));
    assertEquals(
        List.of(activity, decision, interaction),
        ledger.getExternalIdRecordsAsync("call-1").toCompletableFuture().join());
    assertTrue(ledger.getExternalIdRecords("unknown").isEmpty());
    // a record seeded with an external id is also read by its own id
    assertEquals(interaction, ledger.getInteraction("interaction-1"));
  }

  @Test
  public void listsAClassificationRecordOfAnExternalId() {
    var classification = classification("c1", Optional.empty(), Instant.ofEpochSecond(1));
    var ledger = TestLedgerClient.create().seed("call-1", classification);

    assertEquals(List.of(classification), ledger.getExternalIdRecords("call-1"));
    assertEquals(classification, ledger.getClassification("c1"));
  }

  @Test
  public void listsTheLaterSeededRecordFirstWhenTimestampsAreEqual() {
    var t0 = Instant.parse("2026-01-01T00:00:00Z");
    var activity = activity("activity-1", "flow-1", t0);
    var interaction = interaction("interaction-1", "support-agent", "session-1", t0);
    var decision = decision("decision-1", "interaction-1", "session-1", t0);
    var ledger =
        TestLedgerClient.create()
            .seed("call-1", activity)
            .seed("call-1", interaction)
            .seed("call-1", decision);

    assertEquals(List.of(decision, interaction, activity), ledger.getExternalIdRecords("call-1"));
  }

  @Test
  public void listsAtMostTheHundredNewestRecordsOfAnExternalId() {
    var t0 = Instant.parse("2026-01-01T00:00:00Z");
    var ledger = TestLedgerClient.create();
    for (int i = 0; i < 101; i++) {
      ledger.seed(
          "call-1",
          interaction("interaction-" + i, "support-agent", "session-1", t0.plusSeconds(i)));
    }

    var records = ledger.getExternalIdRecords("call-1");
    assertEquals(100, records.size());
    assertEquals("interaction-100", ((InteractionRecord) records.get(0)).interactionId());
    assertEquals("interaction-1", ((InteractionRecord) records.get(99)).interactionId());
  }

  @Test
  public void rejectsAnExternalIdThatTheRuntimeDoesNotAccept() {
    var interaction = interaction("interaction-1", "support-agent", "session-1", Instant.EPOCH);
    var ledger = TestLedgerClient.create();
    assertThrows(NullPointerException.class, () -> ledger.seed(null, interaction));
    assertThrows(IllegalArgumentException.class, () -> ledger.seed("", interaction));
    assertThrows(IllegalArgumentException.class, () -> ledger.seed("x".repeat(257), interaction));
    assertThrows(IllegalArgumentException.class, () -> ledger.seed("call\u0000-1", interaction));
    assertTrue(ledger.getExternalIdRecords("").isEmpty());
  }

  @Test
  public void rejectsAnEvaluationRecordWithAnExternalId() {
    var evaluation = interactionEvaluation("evaluation-1", "interaction-1", Instant.EPOCH);
    assertThrows(
        IllegalArgumentException.class, () -> TestLedgerClient.create().seed("call-1", evaluation));
  }

  @Test
  public void fetchesASeededClassificationById() {
    var classification =
        new ClassificationRecord(
            "c1",
            "sentiment-classifier",
            Optional.of(0.9),
            Optional.of("positive"),
            Optional.of(0.8),
            Map.of("source", "judge"),
            Optional.of("flow-1"),
            Optional.of("evaluation-1"),
            Instant.ofEpochSecond(1));
    var ledger = TestLedgerClient.create().seed(classification);

    assertEquals(classification, ledger.getClassification("c1"));
    assertEquals(classification, ledger.getClassificationAsync("c1").toCompletableFuture().join());
    assertThrows(NoSuchElementException.class, () -> ledger.getClassification("c2"));
    var asyncFailure =
        assertThrows(
            CompletionException.class,
            () -> ledger.getClassificationAsync("c2").toCompletableFuture().join());
    assertInstanceOf(NoSuchElementException.class, asyncFailure.getCause());
  }
}
