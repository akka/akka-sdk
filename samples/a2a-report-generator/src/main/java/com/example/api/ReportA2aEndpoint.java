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

@Acl(allow = @Acl.Matcher(principal = Acl.Principal.ALL))
@A2aEndpoint(
  path = "/a2a/report",
  name = "Report Generator",
  description = "Generates a report about a topic",
  version = "1.0.0",
  skills = {
    @A2aSkill(
      id = "generate-report",
      name = "Generate a report",
      description = "Generates a report about the topic in the message",
      tags = { "report" },
      examples = { "Solar energy" }
    ),
  }
)
public class ReportA2aEndpoint extends AbstractA2aEndpoint {

  private final ComponentClient componentClient;

  public ReportA2aEndpoint(ComponentClient componentClient) {
    this.componentClient = componentClient;
  }

  // tag::on-message[]
  @Override
  public A2aResponse onMessage(A2aUserMessage message) {
    if (message.taskId().isPresent()) {
      return A2aAgentMessage.text("The report is already running."); // <1>
    }

    var topic = message.text();

    if (topic.isBlank()) {
      return A2aAgentMessage.text("Send the topic of the report."); // <2>
    }

    var taskId = UUID.randomUUID().toString(); // <3>
    var startedAt = Instant.now();
    componentClient
      .forWorkflow(taskId)
      .method(ReportWorkflow::start)
      .invoke(new ReportWorkflow.StartReport(topic, message.contextId(), startedAt));

    return toTask(taskId, ReportState.started(topic, message.contextId(), startedAt)); // <4>
  }

  // end::on-message[]

  // tag::get-task[]
  @Override
  public Optional<A2aTask> getTask(String taskId) {
    if (!isUuid(taskId)) {
      return Optional.empty(); // <1>
    }

    try {
      var state = componentClient.forWorkflow(taskId).method(ReportWorkflow::get).invoke();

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
    if (state.report().isEmpty()) {
      var status = workingStatus(state.progress(), state.progressedAt());
      return A2aTask.of(taskId, state.contextId(), status);
    }

    var status = completedStatus(state.progressedAt());
    var artifact = reportArtifact(state.report().get());
    return A2aTask.of(taskId, state.contextId(), status).withArtifacts(List.of(artifact));
  }

  private static A2aTask.Status workingStatus(String progress, Instant at) {
    return new A2aTask.Status(
      A2aTask.State.WORKING,
      List.of(A2aPart.text(progress)), // <2>
      at // <3>
    );
  }

  private static A2aTask.Status completedStatus(Instant at) {
    return new A2aTask.Status(A2aTask.State.COMPLETED, List.of(), at);
  }

  private static A2aTask.Artifact reportArtifact(String report) {
    return new A2aTask.Artifact( // <4>
      "report",
      Optional.of("Report"),
      List.of(A2aPart.text(report))
    );
  }

  // end::get-task[]

  // tag::task-updates[]
  @Override
  public Source<A2aTaskUpdate, NotUsed> taskUpdates(String taskId) {
    return componentClient
      .forWorkflow(taskId)
      .notificationStream(ReportWorkflow::updates) // <1>
      .source()
      .mapConcat(ReportA2aEndpoint::toTaskUpdates);
  }

  private static List<A2aTaskUpdate> toTaskUpdates(ReportNotification notification) {
    return switch (notification) {
      case ReportNotification.Progressed progressed -> List.of(
        A2aTaskUpdate.status(workingStatus(progressed.progress(), progressed.at())) // <2>
      );
      case ReportNotification.Completed completed -> List.of(
        A2aTaskUpdate.artifact(reportArtifact(completed.report())), // <3>
        A2aTaskUpdate.status(completedStatus(completed.at())) // <4>
      );
    };
  }
  // end::task-updates[]
}
