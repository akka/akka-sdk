/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.a2a;

import akka.NotUsed;
import akka.javasdk.a2a.A2aAgentMessage;
import akka.javasdk.a2a.A2aPart;
import akka.javasdk.a2a.A2aResponse;
import akka.javasdk.a2a.A2aTask;
import akka.javasdk.a2a.A2aTaskUpdate;
import akka.javasdk.a2a.A2aUserMessage;
import akka.javasdk.a2a.AbstractA2aEndpoint;
import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.a2a.A2aEndpoint;
import akka.javasdk.annotations.a2a.A2aSkill;
import akka.stream.javadsl.Source;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

@A2aEndpoint(
    path = "/a2a/test",
    name = "Test agent",
    description = "An agent for the tests",
    version = "1.2.3",
    providerOrganization = "Example Inc",
    providerUrl = "https://example.com",
    skills = {
      @A2aSkill(
          id = "echo",
          name = "Echo",
          description = "Echoes the text of the message",
          tags = {"test"},
          examples = {"Say hello"})
    })
@Acl(allow = @Acl.Matcher(principal = Acl.Principal.ALL))
public class TestA2aEndpoint extends AbstractA2aEndpoint {

  public static final Instant STARTED_AT = Instant.parse("2026-01-02T03:04:05Z");
  public static final Instant HALF_DONE_AT = Instant.parse("2026-01-02T03:04:05.500Z");
  public static final Instant COMPLETED_AT = Instant.parse("2026-01-02T03:04:06Z");

  private static final Map<String, A2aTask> tasks = new ConcurrentHashMap<>();
  private static final Map<String, A2aTask> streamedTasks = new ConcurrentHashMap<>();
  private static final Map<String, A2aTask> questionTasks = new ConcurrentHashMap<>();

  @Override
  public A2aResponse onMessage(A2aUserMessage message) {
    if (message.taskId().isPresent()) {
      return completeQuestionTask(message.taskId().get(), message);
    }

    if (message.text().equals("fail")) {
      throw new IllegalStateException("the endpoint failed");
    }

    if (message.text().equals("task")) {
      var task = startedTask(message.contextId());
      tasks.put(task.taskId(), task);
      return task;
    }

    if (message.text().equals("streamed task")) {
      var task = startedTask(message.contextId());
      streamedTasks.put(task.taskId(), task);
      return task;
    }

    if (message.text().equals("question task")) {
      var task = questionTask(message.contextId());
      questionTasks.put(task.taskId(), task);
      return task;
    }

    if (message.text().equals("references and extensions")) {
      return A2aAgentMessage.text(
          "referenceTaskIds="
              + String.join(",", message.referenceTaskIds())
              + "|extensions="
              + String.join(",", message.extensions()));
    }

    return A2aAgentMessage.text(
        "echo: "
            + message.text()
            + "|context="
            + requestContext().contextId()
            + "|session="
            + requestContext().sessionId()
            + "|caller="
            + requestContext().callerId().orElse("none"));
  }

  @Override
  public Optional<A2aTask> getTask(String taskId) {
    if (taskId.equals("request-context")) {
      var text =
          "caller="
              + requestContext().callerId().orElse("none")
              + "|context="
              + valueOrExceptionName(() -> requestContext().contextId())
              + "|session="
              + valueOrExceptionName(() -> requestContext().sessionId());

      return Optional.of(
          new A2aTask(
              taskId,
              "ctx-1",
              new A2aTask.Status(A2aTask.State.COMPLETED, List.of(), COMPLETED_AT),
              List.of(new A2aTask.Artifact("a1", Optional.empty(), List.of(A2aPart.text(text)))),
              Map.of()));
    }

    if (streamedTasks.containsKey(taskId)) {
      return Optional.of(streamedTasks.get(taskId));
    }

    if (questionTasks.containsKey(taskId)) {
      return Optional.of(questionTasks.get(taskId));
    }

    return Optional.ofNullable(tasks.get(taskId))
        .map(
            task ->
                new A2aTask(
                    task.taskId(),
                    task.contextId(),
                    completedStatus(),
                    List.of(resultArtifact()),
                    task.metadata()));
  }

  @Override
  public Source<A2aTaskUpdate, NotUsed> taskUpdates(String taskId) {
    var halfDone =
        new A2aTask.Status(A2aTask.State.WORKING, List.of(A2aPart.text("half done")), HALF_DONE_AT);

    return Source.from(
        List.of(
            A2aTaskUpdate.status(halfDone),
            A2aTaskUpdate.artifact(resultArtifact()),
            A2aTaskUpdate.status(completedStatus())));
  }

  private static A2aTask startedTask(String contextId) {
    return A2aTask.of(
        UUID.randomUUID().toString(),
        contextId,
        new A2aTask.Status(
            A2aTask.State.WORKING, List.of(A2aPart.text("working on it")), STARTED_AT));
  }

  private static A2aTask questionTask(String contextId) {
    return A2aTask.of(
        UUID.randomUUID().toString(),
        contextId,
        new A2aTask.Status(
            A2aTask.State.INPUT_REQUIRED, List.of(A2aPart.text("which color?")), STARTED_AT));
  }

  private A2aTask completeQuestionTask(String taskId, A2aUserMessage reply) {
    var text =
        "reply="
            + reply.text()
            + "|message context="
            + reply.contextId()
            + "|request context="
            + requestContext().contextId();
    var artifact = new A2aTask.Artifact("a1", Optional.empty(), List.of(A2aPart.text(text)));

    var question = questionTasks.get(taskId);
    var completed =
        A2aTask.of(taskId, question.contextId(), completedStatus())
            .withArtifacts(List.of(artifact));

    questionTasks.put(taskId, completed);
    return completed;
  }

  private static A2aTask.Status completedStatus() {
    return new A2aTask.Status(A2aTask.State.COMPLETED, List.of(), COMPLETED_AT);
  }

  private static A2aTask.Artifact resultArtifact() {
    return new A2aTask.Artifact("a1", Optional.of("result"), List.of(A2aPart.text("the result")));
  }

  private static String valueOrExceptionName(Supplier<String> value) {
    try {
      return value.get();
    } catch (RuntimeException e) {
      return e.getClass().getSimpleName();
    }
  }
}
