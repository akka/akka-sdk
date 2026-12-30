/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.a2a;

import akka.javasdk.a2a.A2aAgentMessage;
import akka.javasdk.a2a.A2aTask;
import akka.javasdk.a2a.A2aUserMessage;
import akka.javasdk.a2a.AbstractA2aEndpoint;
import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.a2a.A2aEndpoint;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@A2aEndpoint(
    path = "/a2a/secured/",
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
      return A2aAgentMessage.text(
          requestContext().requestHeader("X-Test").map(header -> header.value()).orElse("none"));
    }
    return new A2aAgentMessage(message.parts(), message.metadata());
  }

  @Override
  public Optional<A2aTask> getTask(String taskId) {
    if (!taskId.equals("cancelable")) return Optional.empty();
    return Optional.of(task(A2aTask.State.WORKING));
  }

  @Override
  public Optional<A2aTask> cancelTask(String taskId) {
    return Optional.of(task(A2aTask.State.CANCELED));
  }

  private static A2aTask task(A2aTask.State state) {
    return new A2aTask(
        "cancelable",
        "ctx-1",
        new A2aTask.Status(state, List.of(), CANCELED_AT),
        List.of(),
        Map.of("priority", "high"));
  }
}
