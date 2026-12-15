/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.agent.task;

import static akka.Done.done;

import akka.Done;
import akka.javasdk.NotificationPublisher;
import akka.javasdk.annotations.Component;
import akka.javasdk.eventsourcedentity.EventSourcedEntity;
import akka.javasdk.eventsourcedentity.EventSourcedEntityContext;
import akka.javasdk.impl.agent.TaskExpiry;
import akka.javasdk.impl.agent.task.TaskNotFoundCommandException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * The built-in Event Sourced Entity that stores each task's state and lifecycle history.
 *
 * <p>The Akka runtime registers this entity automatically when a service uses tasks. Application
 * code normally drives tasks through {@link akka.javasdk.client.TaskClient} (via {@code
 * componentClient.forTask(taskId)}) rather than by calling this entity directly. Like any entity,
 * its events can be consumed with a subscribing Consumer, for example to react to task completions.
 *
 * <p>Command validity is governed by the task's {@link TaskStatus}: for example a task can only be
 * assigned when {@code PENDING}, and completion is idempotent once the task is in a terminal state.
 * After {@link #delete}, or after the expiry of a task created with {@code expireAfter}, every
 * command except {@code create} and {@code delete} fails as for a task that does not exist.
 */
@Component(id = "akka-task")
public final class TaskEntity extends EventSourcedEntity<TaskState, TaskEvent> {

  private final String taskId;
  private final NotificationPublisher<TaskNotification> notificationPublisher;

  public TaskEntity(
      EventSourcedEntityContext context,
      NotificationPublisher<TaskNotification> notificationPublisher) {
    this.taskId = context.entityId();
    this.notificationPublisher = notificationPublisher;
  }

  /**
   * Command to create a task, capturing the fields of the {@link Task} it was created from.
   *
   * @param expireAfter how long after the task ends it is deleted, or {@code null} to keep it until
   *     it is deleted
   */
  public record CreateRequest(
      String name,
      String description,
      String instructions,
      String resultTypeName,
      List<String> dependencyTaskIds,
      List<TaskAttachment> attachments,
      List<String> ruleClassNames,
      Duration expireAfter) {

    /**
     * @deprecated Use the constructor with {@code expireAfter}.
     */
    @Deprecated(since = "3.8.0", forRemoval = true)
    public CreateRequest(
        String name,
        String description,
        String instructions,
        String resultTypeName,
        List<String> dependencyTaskIds,
        List<TaskAttachment> attachments,
        List<String> ruleClassNames) {
      this(
          name,
          description,
          instructions,
          resultTypeName,
          dependencyTaskIds,
          attachments,
          ruleClassNames,
          null);
    }
  }

  /** Command to reject a completion result, naming the {@link TaskRule} that rejected it. */
  public record RejectResultRequest(String ruleClassName, String reason) {}

  /** Command to reassign an in-progress task, with context for the new assignee. */
  public record ReassignRequest(String newAssignee, String context) {}

  @Override
  public TaskState emptyState() {
    return TaskState.empty();
  }

  /**
   * Create the task. Fails if a task with this ID already exists. Fails with the not found error if
   * the task was deleted and the runtime has not yet removed its data.
   */
  public Effect<Done> create(CreateRequest request) {
    // A persist on a deleted entity fails, so the id of a deleted task is not free.
    if (isDeleted()) {
      return notFound();
    }
    if (!currentState().taskId().isEmpty()) {
      return effects().error("Task already exists");
    }
    var expireAfter = request.expireAfter();
    if (expireAfter != null && !TaskExpiry.isValid(expireAfter)) {
      return effects().error(TaskExpiry.invalidMessage(expireAfter));
    }
    var deps =
        request.dependencyTaskIds() != null ? request.dependencyTaskIds() : List.<String>of();
    var atts = request.attachments() != null ? request.attachments() : List.<TaskAttachment>of();
    var rules = request.ruleClassNames() != null ? request.ruleClassNames() : List.<String>of();
    return effects()
        .persist(
            new TaskEvent.TaskCreated(
                taskId,
                request.name(),
                request.description(),
                request.instructions(),
                request.resultTypeName(),
                deps,
                atts,
                rules,
                expireAfter))
        .thenReply(__ -> done());
  }

  /** Assign the task to an owner. Only valid when {@code PENDING} and not already assigned. */
  public Effect<Done> assign(String assignee) {
    if (!exists()) {
      return notFound();
    }
    if (currentState().status() != TaskStatus.PENDING) {
      return effects().error("Task can only be assigned when PENDING");
    }
    if (currentState().assignee().isPresent()) {
      return effects().error("Task is already assigned to " + currentState().assignee().get());
    }
    return effects()
        .persist(new TaskEvent.TaskAssigned(taskId, currentState().name(), assignee))
        .thenReply(__ -> done());
  }

  /** Mark the task as in progress. Only valid when {@code ASSIGNED}. */
  public Effect<Done> start() {
    if (!exists()) {
      return notFound();
    }
    if (currentState().status() != TaskStatus.ASSIGNED) {
      return effects().error("Task can only be started when ASSIGNED");
    }
    return effects()
        .persist(new TaskEvent.TaskStarted(taskId, currentState().name()))
        .thenReply(__ -> done());
  }

  /**
   * Complete the task with a serialized result and publish a {@link TaskNotification.Completed}.
   * Idempotent once the task is in any terminal state.
   */
  public Effect<Done> complete(String result) {
    if (!exists()) {
      return notFound();
    }
    if (isTerminal()) {
      return effects().reply(done()); // idempotent for any terminal state
    }
    if (currentState().status() != TaskStatus.ASSIGNED
        && currentState().status() != TaskStatus.IN_PROGRESS
        && currentState().status() != TaskStatus.RESULT_REJECTED) {
      return effects()
          .error("Task can only be completed when ASSIGNED, IN_PROGRESS, or RESULT_REJECTED");
    }
    return persistEnd(new TaskEvent.TaskCompleted(taskId, currentState().name(), result))
        .thenReply(
            __ -> {
              notificationPublisher.publish(
                  new TaskNotification.Completed(taskId, currentState().name(), result));
              return done();
            });
  }

  /**
   * Record that a {@link TaskRule} rejected the completion result and publish a {@link
   * TaskNotification.ResultRejected}. The task moves to {@code RESULT_REJECTED} so the assignee can
   * correct and resubmit.
   */
  public Effect<Done> rejectResult(TaskEntity.RejectResultRequest request) {
    if (!exists()) {
      return notFound();
    }
    if (currentState().status() != TaskStatus.ASSIGNED
        && currentState().status() != TaskStatus.IN_PROGRESS
        && currentState().status() != TaskStatus.RESULT_REJECTED) {
      return effects()
          .error("Task result can only be rejected when ASSIGNED, IN_PROGRESS, or RESULT_REJECTED");
    }
    return effects()
        .persist(
            new TaskEvent.TaskResultRejected(
                taskId, currentState().name(), request.ruleClassName(), request.reason()))
        .thenReply(
            __ -> {
              notificationPublisher.publish(
                  new TaskNotification.ResultRejected(
                      taskId, currentState().name(), request.ruleClassName(), request.reason()));
              return done();
            });
  }

  /**
   * Fail the task and publish a {@link TaskNotification.Failed}. Idempotent once the task is in any
   * terminal state.
   */
  public Effect<Done> fail(String reason) {
    if (!exists()) {
      return notFound();
    }
    if (isTerminal()) {
      return effects().reply(done()); // idempotent for any terminal state
    }
    if (currentState().status() != TaskStatus.ASSIGNED
        && currentState().status() != TaskStatus.IN_PROGRESS
        && currentState().status() != TaskStatus.RESULT_REJECTED) {
      return effects()
          .error("Task can only be failed when ASSIGNED, IN_PROGRESS, or RESULT_REJECTED");
    }
    return persistEnd(new TaskEvent.TaskFailed(taskId, currentState().name(), reason))
        .thenReply(
            __ -> {
              notificationPublisher.publish(
                  new TaskNotification.Failed(taskId, currentState().name(), reason));
              return done();
            });
  }

  /**
   * Cancel the task before execution begins and publish a {@link TaskNotification.Cancelled}. Only
   * valid when {@code PENDING} or {@code ASSIGNED}; idempotent once the task is in any terminal
   * state.
   */
  public Effect<Done> cancel(String reason) {
    if (!exists()) {
      return notFound();
    }
    if (isTerminal()) {
      return effects().reply(done()); // idempotent for any terminal state
    }
    if (currentState().status() != TaskStatus.PENDING
        && currentState().status() != TaskStatus.ASSIGNED) {
      return effects().error("Task can only be cancelled when PENDING or ASSIGNED");
    }
    return persistEnd(new TaskEvent.TaskCancelled(taskId, currentState().name(), reason))
        .thenReply(
            __ -> {
              notificationPublisher.publish(
                  new TaskNotification.Cancelled(taskId, currentState().name(), reason));
              return done();
            });
  }

  /** Reassign the task to a new owner. Only valid when {@code IN_PROGRESS}. */
  public Effect<Done> reassign(ReassignRequest request) {
    if (!exists()) {
      return notFound();
    }
    if (currentState().status() != TaskStatus.IN_PROGRESS) {
      return effects().error("Task can only be reassigned when IN_PROGRESS");
    }
    return effects()
        .persist(
            new TaskEvent.TaskReassigned(
                taskId, currentState().name(), request.newAssignee(), request.context()))
        .thenReply(__ -> done());
  }

  /**
   * Delete the task. Only valid when the task has ended: {@code COMPLETED}, {@code FAILED} or
   * {@code CANCELLED}. Succeeds without change when the task does not exist or was deleted.
   */
  public Effect<Done> delete() {
    // An id that never existed and the id of a deleted task whose data the runtime has removed look
    // the same, so a repeated delete succeeds.
    if (!exists()) {
      return effects().reply(done());
    }
    if (!isTerminal()) {
      return effects().error("Task can only be deleted when COMPLETED, FAILED or CANCELLED");
    }
    return effects()
        .persist(new TaskEvent.TaskDeleted(taskId, currentState().name()))
        .deleteEntity()
        .thenReply(__ -> done());
  }

  // Persists the event that ends the task, with the TTL of the task. The TTL counts from this
  // persist. The entity persists only a delete after it.
  private Effect.OnSuccessBuilder<TaskState> persistEnd(TaskEvent event) {
    var persist = effects().persist(event);
    return currentState().expireAfter().map(persist::expireAfter).orElse(persist);
  }

  private boolean exists() {
    return !isDeleted() && !currentState().taskId().isEmpty();
  }

  private <T> ReadOnlyEffect<T> notFound() {
    return effects().error(new TaskNotFoundCommandException());
  }

  private boolean isTerminal() {
    return currentState().status() == TaskStatus.COMPLETED
        || currentState().status() == TaskStatus.FAILED
        || currentState().status() == TaskStatus.CANCELLED;
  }

  /** The stream of {@link TaskNotification}s published by this task. */
  public NotificationPublisher.NotificationStream<TaskNotification> notifications() {
    return notificationPublisher.stream();
  }

  /** The task's current state. Fails if the task does not exist. */
  public ReadOnlyEffect<TaskState> getState() {
    if (!exists()) {
      return notFound();
    }
    return effects().reply(currentState());
  }

  @Override
  public TaskState applyEvent(TaskEvent event) {
    return switch (event) {
      case TaskEvent.TaskCreated e ->
          new TaskState(
              e.taskId(),
              e.name(),
              e.description(),
              e.instructions(),
              TaskStatus.PENDING,
              e.resultTypeName(),
              Optional.empty(),
              Optional.empty(),
              e.dependencyTaskIds() != null ? e.dependencyTaskIds() : List.of(),
              Optional.empty(),
              e.attachments() != null ? e.attachments() : List.of(),
              List.of(),
              e.ruleClassNames() != null ? e.ruleClassNames() : List.of(),
              Optional.ofNullable(e.expireAfter()));
      case TaskEvent.TaskAssigned e -> currentState().withAssignee(e.assignee());
      case TaskEvent.TaskStarted e -> currentState().withStatus(TaskStatus.IN_PROGRESS);
      case TaskEvent.TaskCompleted e -> currentState().withResult(e.result());
      case TaskEvent.TaskResultRejected e -> currentState().withResultRejection(e.reason());
      case TaskEvent.TaskFailed e -> currentState().withFailure(e.reason());
      case TaskEvent.TaskCancelled e -> currentState().withCancellation(e.reason());
      case TaskEvent.TaskReassigned e ->
          currentState().withReassignment(e.newAssignee(), e.context());
      case TaskEvent.TaskDeleted e -> currentState();
    };
  }
}
