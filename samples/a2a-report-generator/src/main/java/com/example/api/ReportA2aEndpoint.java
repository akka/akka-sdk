package com.example.api;

import akka.NotUsed;
import akka.javasdk.CommandException;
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
import akka.javasdk.client.ComponentClient;
import akka.stream.javadsl.Source;
import com.example.application.ReportWorkflow;
import com.example.domain.ReportNotification;
import com.example.domain.ReportState;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

// tag::identity[]
@Acl(allow = @Acl.Matcher(principal = Acl.Principal.ALL))
@JWT(
  validate = JWT.JwtMethodMode.BEARER_TOKEN,
  bearerTokenIssuers = "my-issuer", // <1>
  staticClaims = @JWT.StaticClaim(claim = "sub", pattern = "\\S+") // <2>
)
// end::identity[]
@A2aEndpoint(
  path = "/a2a/report",
  name = "Report Generator",
  description = "Generates a report about a topic",
  version = "1.0.0",
  skills = {
    @A2aSkill(
      id = "short-report",
      name = "Generate a short report",
      description = "Generates a short report about the topic in the message",
      tags = { "report" },
      examples = { "Solar energy" }
    ),
    @A2aSkill(
      id = "long-report",
      name = "Generate a long report",
      description = "Generates a long report. The agent asks a question during the report.",
      tags = { "report" },
      examples = { "Long report: solar energy" }
    ),
  }
)
public class ReportA2aEndpoint extends AbstractA2aEndpoint {

  // tag::on-message[]
  private static final String LONG_REPORT = "long report:";

  // end::on-message[]
  private final ComponentClient componentClient;

  public ReportA2aEndpoint(ComponentClient componentClient) {
    this.componentClient = componentClient;
  }

  // tag::on-message[]
  @Override
  public A2aResponse onMessage(A2aUserMessage message) {
    if (message.taskId().isPresent()) {
      return continueTask(message.taskId().get(), message.text()); // <1>
    }

    var text = message.text();
    var isLong = text.toLowerCase().startsWith(LONG_REPORT); // <2>
    var type = isLong ? ReportState.Type.LONG : ReportState.Type.SHORT;
    var topic = isLong ? text.substring(LONG_REPORT.length()).strip() : text;

    if (topic.isBlank()) {
      return A2aAgentMessage.text("Send the topic of the report."); // <3>
    }

    var taskId = UUID.randomUUID().toString(); // <4>
    var startedAt = Instant.now();
    // tag::store-owner[]
    var owner = requestContext().callerId().orElseThrow();
    componentClient
      .forWorkflow(taskId)
      .method(ReportWorkflow::start)
      .invoke(
        new ReportWorkflow.StartReport(owner, type, topic, message.contextId(), startedAt)
      );
    // end::store-owner[]

    var state = ReportState.started(owner, type, topic, message.contextId(), startedAt);
    return toTask(taskId, state); // <5>
  }

  // end::on-message[]

  // tag::continue-task[]
  private A2aTask continueTask(String taskId, String input) {
    if (input.isBlank()) {
      return getTask(taskId).orElseThrow(); // <1>
    }

    try {
      var state = componentClient
        .forWorkflow(taskId)
        .method(ReportWorkflow::provideInput) // <2>
        .invoke(input);

      return toTask(taskId, state); // <3>
    } catch (CommandException e) {
      return getTask(taskId).orElseThrow(); // <4>
    }
  }

  // end::continue-task[]

  // tag::get-task[]
  @Override
  public Optional<A2aTask> getTask(String taskId) {
    if (!isUuid(taskId)) {
      return Optional.empty(); // <1>
    }

    try {
      // tag::check-owner[]
      var state = componentClient.forWorkflow(taskId).method(ReportWorkflow::get).invoke();

      if (!requestContext().callerId().equals(Optional.of(state.owner()))) {
        return Optional.empty(); // <1>
      }
      // end::check-owner[]

      return Optional.of(toTask(taskId, state));
    } catch (CommandException e) {
      return Optional.empty(); // <1>
    }
  }

  private static boolean isUuid(String taskId) {
    try {
      UUID.fromString(taskId);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static A2aTask toTask(String taskId, ReportState state) {
    return switch (state.status()) {
      case WORKING -> {
        var status = workingStatus(state.progress(), state.progressedAt());
        yield A2aTask.of(taskId, state.contextId(), status);
      }
      case WAITING_FOR_INPUT -> {
        var status = inputRequiredStatus(state.progress(), state.progressedAt());
        yield A2aTask.of(taskId, state.contextId(), status);
      }
      case COMPLETED -> {
        var status = completedStatus(state.progressedAt());
        var artifact = reportArtifact(state.report().orElseThrow());
        yield A2aTask.of(taskId, state.contextId(), status).withArtifacts(List.of(artifact));
      }
      case FAILED -> {
        var status = failedStatus(state.progress(), state.progressedAt());
        yield A2aTask.of(taskId, state.contextId(), status);
      }
      case CANCELED -> {
        var status = canceledStatus(state.progressedAt());
        yield A2aTask.of(taskId, state.contextId(), status);
      }
    };
  }

  private static A2aTask.Status workingStatus(String progress, Instant at) {
    return new A2aTask.Status(
      A2aTask.State.WORKING,
      List.of(A2aPart.text(progress)), // <2>
      at // <3>
    );
  }

  private static A2aTask.Status inputRequiredStatus(String question, Instant at) {
    return new A2aTask.Status(
      A2aTask.State.INPUT_REQUIRED,
      List.of(A2aPart.text(question)),
      at
    );
  }

  private static A2aTask.Status completedStatus(Instant at) {
    return new A2aTask.Status(A2aTask.State.COMPLETED, List.of(), at);
  }

  private static A2aTask.Status failedStatus(String reason, Instant at) {
    return new A2aTask.Status(A2aTask.State.FAILED, List.of(A2aPart.text(reason)), at);
  }

  private static A2aTask.Status canceledStatus(Instant at) {
    return new A2aTask.Status(A2aTask.State.CANCELED, List.of(), at);
  }

  private static A2aTask.Artifact reportArtifact(String report) {
    return new A2aTask.Artifact( // <4>
      "report",
      Optional.of("Report"),
      List.of(A2aPart.text(report))
    );
  }

  // end::get-task[]

  // tag::cancel-task[]
  @Override
  public Optional<A2aTask> cancelTask(String taskId) { // <1>
    try {
      var state = componentClient.forWorkflow(taskId).method(ReportWorkflow::cancel).invoke();

      return Optional.of(toTask(taskId, state)); // <2>
    } catch (CommandException e) {
      return Optional.empty(); // <3>
    }
  }

  // end::cancel-task[]

  // tag::task-updates[]
  @Override
  public Source<A2aTaskUpdate, NotUsed> taskUpdates(String taskId) { // <1>
    return componentClient
      .forWorkflow(taskId)
      .notificationStream(ReportWorkflow::updates) // <2>
      .source()
      .mapConcat(ReportA2aEndpoint::toTaskUpdates);
  }

  private static List<A2aTaskUpdate> toTaskUpdates(ReportNotification notification) {
    return switch (notification) {
      case ReportNotification.Progressed progressed -> List.of(
        A2aTaskUpdate.status(workingStatus(progressed.progress(), progressed.at())) // <3>
      );
      case ReportNotification.InputRequired required -> List.of(
        A2aTaskUpdate.status(inputRequiredStatus(required.question(), required.at()))
      );
      case ReportNotification.Completed completed -> List.of(
        A2aTaskUpdate.artifact(reportArtifact(completed.report())), // <4>
        A2aTaskUpdate.status(completedStatus(completed.at())) // <5>
      );
      case ReportNotification.Failed failed -> List.of(
        A2aTaskUpdate.status(failedStatus(failed.reason(), failed.at()))
      );
      case ReportNotification.Canceled canceled -> List.of(
        A2aTaskUpdate.status(canceledStatus(canceled.at()))
      );
    };
  }
  // end::task-updates[]
}
