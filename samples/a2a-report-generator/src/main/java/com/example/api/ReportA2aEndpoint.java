package com.example.api;

import akka.javasdk.CommandException;
import akka.javasdk.a2a.A2aAgentMessage;
import akka.javasdk.a2a.A2aPart;
import akka.javasdk.a2a.A2aResponse;
import akka.javasdk.a2a.A2aTask;
import akka.javasdk.a2a.A2aUserMessage;
import akka.javasdk.a2a.AbstractA2aEndpoint;
import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.a2a.A2aEndpoint;
import akka.javasdk.annotations.a2a.A2aSkill;
import akka.javasdk.client.ComponentClient;
import com.example.application.ReportWorkflow;
import com.example.domain.ReportState;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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
    var topic = message.text();

    if (topic.isBlank()) {
      return A2aAgentMessage.text("Send the topic of the report."); // <1>
    }

    var taskId = UUID.randomUUID().toString(); // <2>
    var startedAt = Instant.now();
    componentClient
      .forWorkflow(taskId)
      .method(ReportWorkflow::start)
      .invoke(new ReportWorkflow.StartReport(topic, message.contextId(), startedAt));

    var status = new A2aTask.Status(A2aTask.State.WORKING, List.of(), startedAt); // <3>
    return new A2aTask(taskId, message.contextId(), status, List.of(), Map.of());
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
      var status = new A2aTask.Status(
        A2aTask.State.WORKING, // <2>
        List.of(A2aPart.text(state.progress())),
        state.progressedAt() // <3>
      );
      return new A2aTask(taskId, state.contextId(), status, List.of(), Map.of());
    }

    var status = new A2aTask.Status(
      A2aTask.State.COMPLETED,
      List.of(),
      state.progressedAt()
    );
    var artifact = new A2aTask.Artifact( // <4>
      "report",
      Optional.of("Report"),
      List.of(A2aPart.text(state.report().get()))
    );
    return new A2aTask(taskId, state.contextId(), status, List.of(artifact), Map.of());
  }
  // end::get-task[]
}
