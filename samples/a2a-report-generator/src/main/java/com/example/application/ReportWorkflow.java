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
    String topic,
    String contextId,
    Instant startedAt
  ) {}

  private final NotificationPublisher<ReportNotification> notificationPublisher;
  private final int totalUpdates;
  private final Duration updateDelay;

  public ReportWorkflow(
    NotificationPublisher<ReportNotification> notificationPublisher,
    Config config
  ) {
    this.notificationPublisher = notificationPublisher;
    this.totalUpdates = config.getInt("report.total-updates");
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

    if (currentState().updateCount() >= totalUpdates) {
      return timeoutEffects().error("report has all its updates");
    }

    var part = currentState().updateCount() + 1;
    var progress = "Finished part " + part + " of " + totalUpdates + ".";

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

    if (currentState().updateCount() < totalUpdates) {
      return stepEffects().thenPause(untilNextUpdate());
    }

    return stepEffects().thenTransitionTo(ReportWorkflow::writeStep);
  }

  // tag::publish[]
  @StepName("write")
  private StepEffect writeStep() {
    var report = "Report: " + currentState().topic() + "\n\nThis report has no findings.";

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

    if (currentState().status() != ReportState.Status.WORKING) {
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
}
