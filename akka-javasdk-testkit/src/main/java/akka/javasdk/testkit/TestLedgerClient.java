/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit;

import akka.javasdk.ledger.ActivityRecord;
import akka.javasdk.ledger.ClassificationRecord;
import akka.javasdk.ledger.EvaluationRecord;
import akka.javasdk.ledger.FlowPage;
import akka.javasdk.ledger.FlowRecord;
import akka.javasdk.ledger.GuardrailDecisionRecord;
import akka.javasdk.ledger.InteractionRecord;
import akka.javasdk.ledger.LedgerClient;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * An in-memory {@link LedgerClient} for unit tests.
 *
 * <p>Seed it with {@link InteractionRecord}s via {@link #seed(InteractionRecord)}, with {@link
 * EvaluationRecord}s via {@link #seed(EvaluationRecord)}, with {@link ClassificationRecord}s via
 * {@link #seed(ClassificationRecord)}, with {@link GuardrailDecisionRecord}s via {@link
 * #seed(GuardrailDecisionRecord)}, or with {@link ActivityRecord}s via {@link
 * #seed(ActivityRecord)}, and pass it to the component under test (for example an {@link
 * akka.javasdk.evaluation.Evaluator} constructed by an {@link EvaluatorTestKit}) to assert it
 * fetches and uses them, with no database.
 *
 * <p>{@link #getFlowRecords(String)} returns the seeded interactions, guardrail decisions, activity
 * records, evaluations and classifications with that flow id. An evaluation with no flow id is in
 * the flow of its interaction, if that interaction is seeded. They come in the order they were
 * seeded. Pass a position only back to {@link #getFlowRecords(String, long)}.
 */
public final class TestLedgerClient implements LedgerClient {

  private static final int FLOW_PAGE_LIMIT = 100;
  private static final int EXTERNAL_ID_READ_LIMIT = 100;
  private static final int MAX_EXTERNAL_ID_LENGTH = 256;

  private final ConcurrentMap<String, InteractionRecord> records = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, EvaluationRecord> evaluations = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, ClassificationRecord> classifications =
      new ConcurrentHashMap<>();
  private final ConcurrentMap<String, GuardrailDecisionRecord> guardrailDecisions =
      new ConcurrentHashMap<>();
  private final ConcurrentMap<String, ActivityRecord> activities = new ConcurrentHashMap<>();

  // The order in which the records were seeded, which orders the records of a flow and gives their
  // positions. A record that is seeded again takes its new place. A seed writes the order before
  // the record, so a flow read that runs during a seed finds the order of every record it reads.
  // Replaced records stay in the map.
  private final AtomicLong seedCount = new AtomicLong();
  private final Map<FlowRecord, Long> seedOrder =
      Collections.synchronizedMap(new IdentityHashMap<>());

  // The external id of each record that was seeded with one.
  private final Map<FlowRecord, String> externalIds =
      Collections.synchronizedMap(new IdentityHashMap<>());

  /** Create an empty in-memory ledger client. */
  public static TestLedgerClient create() {
    return new TestLedgerClient();
  }

  /**
   * Seed a record, keyed by its {@link InteractionRecord#interactionId()}. Replaces any existing
   * record with the same id.
   *
   * @param record the record to seed
   * @return this client, for chaining
   */
  public TestLedgerClient seed(InteractionRecord record) {
    seedOrder.put(record, seedCount.getAndIncrement());
    records.put(record.interactionId(), record);
    return this;
  }

  @Override
  public InteractionRecord getInteraction(String interactionId) {
    var record = records.get(interactionId);
    if (record == null) {
      throw new NoSuchElementException("No interaction with id [" + interactionId + "]");
    }
    return record;
  }

  @Override
  public CompletionStage<InteractionRecord> getInteractionAsync(String interactionId) {
    var record = records.get(interactionId);
    if (record == null) {
      return CompletableFuture.failedFuture(
          new NoSuchElementException("No interaction with id [" + interactionId + "]"));
    }
    return CompletableFuture.completedFuture(record);
  }

  /**
   * Seed an evaluation record, keyed by its {@link EvaluationRecord#evaluationId()}. Replaces any
   * existing record with the same id.
   *
   * @param record the record to seed
   * @return this client, for chaining
   */
  public TestLedgerClient seed(EvaluationRecord record) {
    seedOrder.put(record, seedCount.getAndIncrement());
    evaluations.put(record.evaluationId(), record);
    return this;
  }

  @Override
  public EvaluationRecord getEvaluation(String evaluationId) {
    var record = evaluations.get(evaluationId);
    if (record == null) {
      throw new NoSuchElementException("No evaluation with id [" + evaluationId + "]");
    }
    return record;
  }

  @Override
  public CompletionStage<EvaluationRecord> getEvaluationAsync(String evaluationId) {
    var record = evaluations.get(evaluationId);
    if (record == null) {
      return CompletableFuture.failedFuture(
          new NoSuchElementException("No evaluation with id [" + evaluationId + "]"));
    }
    return CompletableFuture.completedFuture(record);
  }

  /**
   * Seed a classification record, keyed by its {@link ClassificationRecord#classificationId()}.
   * Replaces any existing record with the same id.
   *
   * @param record the record to seed
   * @return this client, for chaining
   */
  public TestLedgerClient seed(ClassificationRecord record) {
    seedOrder.put(record, seedCount.getAndIncrement());
    classifications.put(record.classificationId(), record);
    return this;
  }

  @Override
  public ClassificationRecord getClassification(String classificationId) {
    var record = classifications.get(classificationId);
    if (record == null) {
      throw new NoSuchElementException("No classification with id [" + classificationId + "]");
    }
    return record;
  }

  @Override
  public CompletionStage<ClassificationRecord> getClassificationAsync(String classificationId) {
    var record = classifications.get(classificationId);
    if (record == null) {
      return CompletableFuture.failedFuture(
          new NoSuchElementException("No classification with id [" + classificationId + "]"));
    }
    return CompletableFuture.completedFuture(record);
  }

  @Override
  public List<EvaluationRecord> getEvaluations(String interactionId) {
    return evaluations.values().stream()
        .filter(
            record ->
                record.subject() instanceof EvaluationRecord.Subject.Interaction interaction
                    && interaction.interactionId().equals(interactionId))
        .sorted(Comparator.comparing(EvaluationRecord::timestamp).reversed())
        .toList();
  }

  @Override
  public CompletionStage<List<EvaluationRecord>> getEvaluationsAsync(String interactionId) {
    return CompletableFuture.completedFuture(getEvaluations(interactionId));
  }

  @Override
  public List<EvaluationRecord> getWorkflowEvaluations(
      String workflowComponentId, String workflowId) {
    return evaluations.values().stream()
        .filter(
            record ->
                record.subject() instanceof EvaluationRecord.Subject.Workflow workflow
                    && workflow.workflowComponentId().equals(workflowComponentId)
                    && workflow.workflowId().equals(workflowId))
        .sorted(Comparator.comparing(EvaluationRecord::timestamp).reversed())
        .toList();
  }

  @Override
  public CompletionStage<List<EvaluationRecord>> getWorkflowEvaluationsAsync(
      String workflowComponentId, String workflowId) {
    return CompletableFuture.completedFuture(
        getWorkflowEvaluations(workflowComponentId, workflowId));
  }

  @Override
  public List<InteractionRecord> getInteractions(String agentComponentId, String sessionId) {
    return records.values().stream()
        .filter(
            record ->
                record.agentComponentId().equals(agentComponentId)
                    && record.sessionId().equals(sessionId))
        .sorted(Comparator.comparing(InteractionRecord::timestamp).reversed())
        .toList();
  }

  @Override
  public CompletionStage<List<InteractionRecord>> getInteractionsAsync(
      String agentComponentId, String sessionId) {
    return CompletableFuture.completedFuture(getInteractions(agentComponentId, sessionId));
  }

  /**
   * Seed a guardrail decision record, keyed by its {@link GuardrailDecisionRecord#recordId()}.
   * Replaces any existing record with the same id.
   *
   * @param record the record to seed
   * @return this client, for chaining
   */
  public TestLedgerClient seed(GuardrailDecisionRecord record) {
    seedOrder.put(record, seedCount.getAndIncrement());
    guardrailDecisions.put(record.recordId(), record);
    return this;
  }

  @Override
  public List<GuardrailDecisionRecord> getGuardrailDecisions(String interactionId) {
    return guardrailDecisions.values().stream()
        .filter(record -> record.interactionId().equals(interactionId))
        .sorted(Comparator.comparing(GuardrailDecisionRecord::timestamp).reversed())
        .toList();
  }

  @Override
  public CompletionStage<List<GuardrailDecisionRecord>> getGuardrailDecisionsAsync(
      String interactionId) {
    return CompletableFuture.completedFuture(getGuardrailDecisions(interactionId));
  }

  /**
   * Seed an activity record, keyed by its {@link ActivityRecord#recordId()}. Replaces any existing
   * record with the same id.
   *
   * @param record the record to seed
   * @return this client, for chaining
   */
  public TestLedgerClient seed(ActivityRecord record) {
    seedOrder.put(record, seedCount.getAndIncrement());
    activities.put(record.recordId(), record);
    return this;
  }

  /**
   * Seed an interaction, a guardrail decision, an activity or a classification record, as {@link
   * #seed(InteractionRecord)}, {@link #seed(GuardrailDecisionRecord)}, {@link
   * #seed(ActivityRecord)} or {@link #seed(ClassificationRecord)} does, and give it an external id.
   * {@link #getExternalIdRecords(String)} returns the record for that id.
   *
   * @param externalId the external id of the record, at most 256 characters and without the null
   *     character U+0000
   * @param record the record to seed
   * @return this client, for chaining
   * @throws IllegalArgumentException if the external id is empty, is longer than 256 characters or
   *     holds the null character U+0000, or if the record is an evaluation record, which carries no
   *     external id
   * @throws NullPointerException if {@code externalId} is null
   */
  public TestLedgerClient seed(String externalId, FlowRecord record) {
    if (externalId == null) {
      throw new NullPointerException("External id is null");
    }
    if (externalId.isEmpty()) {
      throw new IllegalArgumentException("Empty external id not allowed");
    }
    if (externalId.length() > MAX_EXTERNAL_ID_LENGTH) {
      throw new IllegalArgumentException(
          "External id is longer than " + MAX_EXTERNAL_ID_LENGTH + " characters");
    }
    if (externalId.indexOf('\u0000') >= 0) {
      throw new IllegalArgumentException("External id with the null character U+0000 not allowed");
    }
    switch (record) {
      case InteractionRecord interaction -> seed(interaction);
      case GuardrailDecisionRecord decision -> seed(decision);
      case ActivityRecord activity -> seed(activity);
      case ClassificationRecord classification -> seed(classification);
      case EvaluationRecord ignored ->
          throw new IllegalArgumentException("An evaluation record carries no external id");
    }
    externalIds.put(record, externalId);
    return this;
  }

  /**
   * The seeded records with the given external id, newest first by their timestamp, at most the 100
   * newest. Two records with the same timestamp come in descending order of their record id. See
   * {@link #seed(String, FlowRecord)}.
   */
  @Override
  public List<FlowRecord> getExternalIdRecords(String externalId) {
    List<FlowRecord> seeded = new ArrayList<>(records.values());
    seeded.addAll(guardrailDecisions.values());
    seeded.addAll(activities.values());
    seeded.addAll(classifications.values());
    return seeded.stream()
        .filter(record -> externalId.equals(externalIds.get(record)))
        .sorted(
            Comparator.comparing(FlowRecord::timestamp)
                .thenComparing(FlowRecord::recordId)
                .reversed())
        .limit(EXTERNAL_ID_READ_LIMIT)
        .toList();
  }

  @Override
  public CompletionStage<List<FlowRecord>> getExternalIdRecordsAsync(String externalId) {
    return CompletableFuture.completedFuture(getExternalIdRecords(externalId));
  }

  @Override
  public FlowPage getFlowRecords(String flowId) {
    return getFlowRecords(flowId, 0);
  }

  @Override
  public FlowPage getFlowRecords(String flowId, long fromPosition) {
    if (flowId.isEmpty()) {
      throw new IllegalArgumentException("The flow id must not be empty");
    }
    if (fromPosition < 0) {
      throw new IllegalArgumentException(
          "The from position must not be negative, but was [" + fromPosition + "]");
    }
    var inFlow = Optional.of(flowId);
    var interactions =
        records.values().stream().filter(record -> record.flowId().equals(inFlow)).toList();
    var interactionIds =
        interactions.stream().map(InteractionRecord::interactionId).collect(Collectors.toSet());

    var flowRecords = new ArrayList<FlowRecord>(interactions);
    guardrailDecisions.values().stream()
        .filter(record -> record.flowId().equals(inFlow))
        .forEach(flowRecords::add);
    activities.values().stream()
        .filter(record -> record.flowId().equals(flowId))
        .forEach(flowRecords::add);
    evaluations.values().stream()
        .filter(
            record ->
                record.flowId().isPresent()
                    ? record.flowId().equals(inFlow)
                    : record.subject() instanceof EvaluationRecord.Subject.Interaction interaction
                        && interactionIds.contains(interaction.interactionId()))
        .forEach(flowRecords::add);
    classifications.values().stream()
        .filter(record -> record.flowId().equals(inFlow))
        .forEach(flowRecords::add);
    // The position of a record is its number in the order of all seeds, starting at 1, so position
    // 0 reads from the start. The read looks up each order once, so a seed during the read cannot
    // change the order while the records are sorted.
    var positioned = new ArrayList<Map.Entry<Long, FlowRecord>>();
    for (FlowRecord record : flowRecords) {
      var position = seedOrder.get(record) + 1;
      if (position >= fromPosition) {
        positioned.add(Map.entry(position, record));
      }
    }
    positioned.sort(Map.Entry.comparingByKey());
    var page = positioned.subList(0, Math.min(FLOW_PAGE_LIMIT, positioned.size()));
    var nextPosition = page.isEmpty() ? fromPosition : page.get(page.size() - 1).getKey() + 1;
    return new FlowPage(
        page.stream().map(Map.Entry::getValue).toList(),
        nextPosition,
        positioned.size() > FLOW_PAGE_LIMIT);
  }

  @Override
  public CompletionStage<FlowPage> getFlowRecordsAsync(String flowId) {
    return getFlowRecordsAsync(flowId, 0);
  }

  @Override
  public CompletionStage<FlowPage> getFlowRecordsAsync(String flowId, long fromPosition) {
    try {
      return CompletableFuture.completedFuture(getFlowRecords(flowId, fromPosition));
    } catch (IllegalArgumentException e) {
      return CompletableFuture.failedFuture(e);
    }
  }
}
