/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.a2a;

import akka.NotUsed;
import akka.javasdk.a2a.A2aAgentMessage;
import akka.javasdk.a2a.A2aPart;
import akka.javasdk.a2a.A2aTask;
import akka.javasdk.a2a.A2aTaskUpdate;
import akka.javasdk.a2a.A2aUserMessage;
import akka.javasdk.a2a.AbstractA2aEndpoint;
import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.a2a.A2aEndpoint;
import akka.stream.javadsl.Source;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@A2aEndpoint(
    path = "a2a/secured/",
    name = "Secured agent",
    description = "Only for services",
    version = "1.0.0")
@Acl(allow = @Acl.Matcher(service = "allowed-service"))
public class SecuredA2aEndpoint extends AbstractA2aEndpoint {

  public static final Instant CANCELED_AT = Instant.parse("2026-01-02T03:04:07Z");

  /** Echoes the parts and the metadata of the message. */
  @Override
  public A2aAgentMessage onMessage(A2aUserMessage message) {
    if (message.text().equals("header")) {
      return A2aAgentMessage.text(headerValues("x-test"));
    }
    if (message.text().equals("version")) {
      return A2aAgentMessage.text(headerValues("a2a-version"));
    }
    return new A2aAgentMessage(message.parts(), message.metadata());
  }

  private String headerValues(String lowercaseName) {
    var values =
        requestContext().allRequestHeaders().stream()
            .filter(header -> header.lowercaseName().equals(lowercaseName))
            .map(header -> header.value())
            .collect(Collectors.joining(","));
    return values.isEmpty() ? "none" : values;
  }

  @Override
  public Optional<A2aTask> getTask(String taskId) {
    if (!List.of("cancelable", "chunked", "broken").contains(taskId)) return Optional.empty();
    return Optional.of(task(taskId, A2aTask.State.WORKING));
  }

  @Override
  public Source<A2aTaskUpdate, NotUsed> taskUpdates(String taskId) {
    if (taskId.equals("broken")) {
      return Source.failed(new IllegalStateException("the updates failed"));
    }
    var completed = task(taskId, A2aTask.State.COMPLETED).status();
    return Source.from(
        List.of(
            chunk("first", false, false),
            chunk("second", true, false),
            chunk("third", true, true),
            new A2aTaskUpdate.StatusUpdate(completed, Map.of("step", "done"))));
  }

  @Override
  public Optional<A2aTask> cancelTask(String taskId) {
    return Optional.of(task(taskId, A2aTask.State.CANCELED));
  }

  public static A2aTaskUpdate chunk(String text, boolean append, boolean lastChunk) {
    var artifact = new A2aTask.Artifact("a1", Optional.empty(), List.of(A2aPart.text(text)));
    return new A2aTaskUpdate.ArtifactUpdate(artifact, append, lastChunk, Map.of("chunk", text));
  }

  private static A2aTask task(String taskId, A2aTask.State state) {
    return new A2aTask(
        taskId,
        "ctx-1",
        new A2aTask.Status(state, List.of(), CANCELED_AT),
        List.of(),
        Map.of("priority", "high"));
  }
}
