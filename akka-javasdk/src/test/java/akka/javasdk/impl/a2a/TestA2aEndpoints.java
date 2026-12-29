/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.a2a;

import akka.NotUsed;
import akka.javasdk.a2a.A2aAgentMessage;
import akka.javasdk.a2a.A2aPart;
import akka.javasdk.a2a.A2aResponse;
import akka.javasdk.a2a.A2aTask;
import akka.javasdk.a2a.A2aTaskUpdate;
import akka.javasdk.a2a.A2aUserMessage;
import akka.javasdk.a2a.AbstractA2aEndpoint;
import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.JWT;
import akka.javasdk.annotations.a2a.A2aEndpoint;
import akka.javasdk.annotations.a2a.A2aSkill;
import akka.stream.javadsl.Source;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class TestA2aEndpoints {

  @Acl(allow = @Acl.Matcher(principal = Acl.Principal.INTERNET))
  @JWT(validate = JWT.JwtMethodMode.BEARER_TOKEN, bearerTokenIssuers = "https://issuer.example.com")
  @A2aEndpoint(
      path = "/a2a/claims",
      name = "Claims",
      description = "Answers questions about claims",
      version = "1.2.3",
      providerOrganization = "Example Inc",
      providerUrl = "https://example.com",
      skills = {
        @A2aSkill(
            id = "status",
            name = "Claim status",
            description = "Tells the status of a claim",
            tags = {"claims"},
            examples = {"What is the status of claim 17?"})
      })
  public static class ClaimsEndpoint extends AbstractA2aEndpoint {
    @Override
    public A2aAgentMessage onMessage(A2aUserMessage message) {
      return A2aAgentMessage.text(
          "session="
              + requestContext().sessionId()
              + ",context="
              + requestContext().contextId()
              + ",text="
              + message.text());
    }
  }

  @A2aEndpoint(name = "Root", description = "Root agent", version = "1.0.0")
  public static class RootEndpoint extends AbstractA2aEndpoint {
    @Override
    public A2aAgentMessage onMessage(A2aUserMessage message) {
      return null;
    }
  }

  @A2aEndpoint(name = "Task", description = "Answers with a task", version = "1.0.0")
  public static class TaskEndpoint extends AbstractA2aEndpoint {
    public static final Instant STATUS_TIMESTAMP = Instant.parse("2026-01-02T03:04:05Z");

    @Override
    public A2aResponse onMessage(A2aUserMessage message) {
      return task("t1", message.contextId(), A2aTask.State.WORKING);
    }

    @Override
    public Optional<A2aTask> getTask(String taskId) {
      return Optional.of(task(taskId, "ctx-1", A2aTask.State.COMPLETED));
    }

    private static A2aTask task(String taskId, String contextId, A2aTask.State state) {
      return new A2aTask(
          taskId,
          contextId,
          new A2aTask.Status(state, List.of(A2aPart.text("status text")), STATUS_TIMESTAMP),
          List.of(
              new A2aTask.Artifact(
                  "a1", Optional.of("report"), List.of(A2aPart.text("artifact text")))),
          Map.of("k", "v"));
    }
  }

  @A2aEndpoint(name = "Streaming", description = "Streams task updates", version = "1.0.0")
  public static class StreamingEndpoint extends AbstractA2aEndpoint {
    @Override
    public A2aAgentMessage onMessage(A2aUserMessage message) {
      return A2aAgentMessage.text("ok");
    }

    @Override
    public Optional<A2aTask> getTask(String taskId) {
      return Optional.empty();
    }

    @Override
    public Source<A2aTaskUpdate, NotUsed> taskUpdates(String taskId) {
      return Source.empty();
    }
  }

  @A2aEndpoint(
      name = "Inherited streaming",
      description = "Inherits the task updates of its superclass",
      version = "1.0.0")
  public static class InheritedStreamingEndpoint extends StreamingEndpoint {}

  @A2aEndpoint(
      name = "Updates without getTask",
      description = "Overrides taskUpdates but not getTask",
      version = "1.0.0")
  public static class UpdatesWithoutGetTaskEndpoint extends AbstractA2aEndpoint {
    @Override
    public A2aAgentMessage onMessage(A2aUserMessage message) {
      return A2aAgentMessage.text("ok");
    }

    @Override
    public Source<A2aTaskUpdate, NotUsed> taskUpdates(String taskId) {
      return Source.empty();
    }
  }

  @A2aEndpoint(name = "Canceling", description = "Cancels tasks", version = "1.0.0")
  public static class CancelingEndpoint extends AbstractA2aEndpoint {
    @Override
    public A2aAgentMessage onMessage(A2aUserMessage message) {
      return A2aAgentMessage.text("ok");
    }

    @Override
    public Optional<A2aTask> getTask(String taskId) {
      return Optional.empty();
    }

    @Override
    public Optional<A2aTask> cancelTask(String taskId) {
      return Optional.empty();
    }
  }

  @A2aEndpoint(
      name = "Cancel without getTask",
      description = "Overrides cancelTask but not getTask",
      version = "1.0.0")
  public static class CancelWithoutGetTaskEndpoint extends AbstractA2aEndpoint {
    @Override
    public A2aAgentMessage onMessage(A2aUserMessage message) {
      return A2aAgentMessage.text("ok");
    }

    @Override
    public Optional<A2aTask> cancelTask(String taskId) {
      return Optional.empty();
    }
  }

  @A2aEndpoint(
      name = "Duplicate skills",
      description = "Has two skills with the same id",
      version = "1.0.0",
      skills = {
        @A2aSkill(id = "same", name = "One", description = "One"),
        @A2aSkill(id = "same", name = "Two", description = "Two")
      })
  public static class DuplicateSkillsEndpoint extends AbstractA2aEndpoint {
    @Override
    public A2aAgentMessage onMessage(A2aUserMessage message) {
      return A2aAgentMessage.text("ok");
    }
  }

  @A2aEndpoint(
      name = "Half provider",
      description = "Has a provider organization and no provider url",
      version = "1.0.0",
      providerOrganization = "Example Inc")
  public static class HalfProviderEndpoint extends AbstractA2aEndpoint {
    @Override
    public A2aAgentMessage onMessage(A2aUserMessage message) {
      return A2aAgentMessage.text("ok");
    }
  }

  @Acl(allow = @Acl.Matcher(principal = Acl.Principal.ALL))
  @A2aEndpoint(name = "Acl on method", description = "Has @Acl on onMessage", version = "1.0.0")
  public static class AclOnMethodEndpoint extends AbstractA2aEndpoint {
    @Override
    @Acl(deny = @Acl.Matcher(principal = Acl.Principal.INTERNET))
    public A2aAgentMessage onMessage(A2aUserMessage message) {
      return A2aAgentMessage.text("ok");
    }
  }

  @A2aEndpoint(name = "Jwt on method", description = "Has @JWT on onMessage", version = "1.0.0")
  public static class JwtOnMethodEndpoint extends AbstractA2aEndpoint {
    @Override
    @JWT(validate = JWT.JwtMethodMode.BEARER_TOKEN)
    public A2aAgentMessage onMessage(A2aUserMessage message) {
      return A2aAgentMessage.text("ok");
    }
  }
}
