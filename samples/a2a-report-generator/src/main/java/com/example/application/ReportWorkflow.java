package com.example.application;

import static akka.Done.done;

import akka.Done;
import akka.javasdk.NotificationPublisher;
import akka.javasdk.NotificationPublisher.NotificationStream;
import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.StepName;
import akka.javasdk.workflow.Workflow;
import com.example.domain.ReportNotification;
import com.example.domain.ReportState;
import com.typesafe.config.Config;
import java.time.Duration;
import java.time.Instant;

@Component(id = "report")
public class ReportWorkflow extends Workflow<ReportState> {

  public record StartReport(
    String owner,
    ReportState.Type type,
    String topic,
    String contextId,
    Instant startedAt
  ) {}

  private final NotificationPublisher<ReportNotification> notificationPublisher;
  private final int shortUpdates;
  private final int longUpdates;
  private final int questionAfter;
  private final Duration inputTimeout;
  private final Duration updateDelay;

  public ReportWorkflow(
    NotificationPublisher<ReportNotification> notificationPublisher,
    Config config
  ) {
    this.notificationPublisher = notificationPublisher;
    this.shortUpdates = config.getInt("report.short-updates");
    this.longUpdates = config.getInt("report.long-updates");
    this.questionAfter = config.getInt("report.question-after");
    this.inputTimeout = config.getDuration("report.input-timeout");
    this.updateDelay = config.getDuration("report.update-delay");
  }

  public Effect<Done> start(StartReport command) {
    if (currentState() != null) {
      return effects().error("report already started");
    }

    return effects()
      .updateState(
        ReportState.started(
          command.owner(),
          command.type(),
          command.topic(),
          command.contextId(),
          command.startedAt()
        )
      )
      .pause(untilNextUpdate())
      .thenReply(done());
  }

  public TimeoutEffect resume() {
    if (currentState() == null) {
      return timeoutEffects().error("report not started");
    }

    if (currentState().updateCount() >= totalUpdates()) {
      return timeoutEffects().thenTransitionTo(ReportWorkflow::writeStep);
    }

    var part = currentState().updateCount() + 1;
    var progress = "Finished part " + part + " of " + totalUpdates() + ".";

    return timeoutEffects()
      .updateState(currentState().withProgress(progress, Instant.now()))
      .thenTransitionTo(ReportWorkflow::publishProgressStep);
  }

  public ReadOnlyEffect<ReportState> get() {
    if (currentState() == null) {
      return effects().error("report not started");
    }

    return effects().reply(currentState());
  }

  @StepName("publish-progress")
  private StepEffect publishProgressStep() {
    notificationPublisher.publish(
      new ReportNotification.Progressed(
        currentState().progress(),
        currentState().progressedAt()
      )
    );

    if (needsInput()) {
      return stepEffects().thenTransitionTo(ReportWorkflow::askForInputStep);
    }

    if (currentState().updateCount() < totalUpdates()) {
      return stepEffects().thenPause(untilNextUpdate());
    }

    return stepEffects().thenTransitionTo(ReportWorkflow::writeStep);
  }

  // tag::input[]
  @StepName("ask-for-input")
  private StepEffect askForInputStep() {
    var question = "The draft is ready. What should the report focus on?";

    return stepEffects()
      .updateState(currentState().waitingForInput(question, Instant.now())) // <1>
      .thenTransitionTo(ReportWorkflow::publishQuestionStep);
  }

  @StepName("publish-question")
  private StepEffect publishQuestionStep() {
    var question = currentState().progress();
    notificationPublisher.publish( // <2>
      new ReportNotification.InputRequired(question, currentState().progressedAt())
    );

    return stepEffects()
      .thenPause( // <3>
        pauseSetting(inputTimeout).onTimeout(ReportWorkflow::endWithoutInput)
      );
  }

  public Effect<ReportState> provideInput(String input) {
    if (currentState() == null) {
      return effects().error("report not started");
    }

    if (currentState().status() != ReportState.Status.WAITING_FOR_INPUT) {
      return effects().error("report does not wait for input"); // <4>
    }

    var continued = currentState().withInput(input, Instant.now());

    return effects()
      .updateState(continued) // <5>
      .pause(untilNextUpdate())
      .thenReply(continued);
  }

  public TimeoutEffect endWithoutInput() {
    return timeoutEffects()
      .updateState(currentState().failed("No input received.", Instant.now()))
      .thenTransitionTo(ReportWorkflow::publishFailedStep);
  }

  // end::input[]

  @StepName("publish-failed")
  private StepEffect publishFailedStep() {
    var reason = currentState().progress();
    notificationPublisher.publish(
      new ReportNotification.Failed(reason, currentState().progressedAt())
    );

    return stepEffects().thenEnd();
  }

  // tag::publish[]
  @StepName("write")
  private StepEffect writeStep() {
    var focus = currentState().input().map(input -> "\nFocus: " + input).orElse("");
    var report =
      "Report: " + currentState().topic() + focus + "\n\nThis report has no findings.";

    return stepEffects()
      .updateState(currentState().withReport(report, Instant.now())) // <1>
      .thenTransitionTo(ReportWorkflow::publishReportStep);
  }

  @StepName("publish-report")
  private StepEffect publishReportStep() {
    var report = currentState().report().orElseThrow();
    notificationPublisher.publish( // <2>
      new ReportNotification.Completed(report, currentState().progressedAt())
    );

    return stepEffects().thenEnd();
  }

  public NotificationStream<ReportNotification> updates() { // <3>
    return notificationPublisher.stream();
  }

  // end::publish[]

  // tag::cancel[]
  public Effect<ReportState> cancel() {
    if (currentState() == null) {
      return effects().error("report not started");
    }

    var status = currentState().status();
    if (
      status != ReportState.Status.WORKING && status != ReportState.Status.WAITING_FOR_INPUT
    ) {
      return effects().error("report already ended"); // <1>
    }

    var canceled = currentState().canceled(Instant.now());

    return effects()
      .updateState(canceled) // <2>
      .transitionTo(ReportWorkflow::publishCanceledStep)
      .thenReply(canceled);
  }

  @StepName("publish-canceled")
  private StepEffect publishCanceledStep() {
    notificationPublisher.publish( // <3>
      new ReportNotification.Canceled(currentState().progressedAt())
    );

    return stepEffects().thenEnd();
  }

  // end::cancel[]

  private PauseSettings untilNextUpdate() {
    return pauseSetting(updateDelay).onTimeout(ReportWorkflow::resume);
  }

  private int totalUpdates() {
    return switch (currentState().type()) {
      case SHORT -> shortUpdates;
      case LONG -> longUpdates;
    };
  }

  private boolean needsInput() {
    return (
      currentState().type() == ReportState.Type.LONG &&
      currentState().input().isEmpty() &&
      currentState().updateCount() >= questionAfter
    );
  }
}
