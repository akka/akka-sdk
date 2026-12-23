package com.example.application;

import static akka.Done.done;

import akka.Done;
import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.StepName;
import akka.javasdk.workflow.Workflow;
import com.example.domain.ReportState;
import java.time.Duration;
import java.time.Instant;

@Component(id = "report")
public class ReportWorkflow extends Workflow<ReportState> {

  public record StartReport(String topic, String contextId, Instant startedAt) {}

  private static final Duration STEP_DURATION = Duration.ofSeconds(2);

  public Effect<Done> start(StartReport command) {
    if (currentState() != null) {
      return effects().error("report already started");
    }

    return effects()
      .updateState(
        ReportState.started(command.topic(), command.contextId(), command.startedAt())
      )
      .transitionTo(ReportWorkflow::collectStep)
      .thenReply(done());
  }

  public ReadOnlyEffect<ReportState> get() {
    if (currentState() == null) {
      return effects().error("report not started");
    }

    return effects().reply(currentState());
  }

  @StepName("collect")
  private StepEffect collectStep() throws InterruptedException {
    Thread.sleep(STEP_DURATION);

    return stepEffects()
      .updateState(currentState().withProgress("Collected the sources.", Instant.now()))
      .thenTransitionTo(ReportWorkflow::analyzeStep);
  }

  @StepName("analyze")
  private StepEffect analyzeStep() throws InterruptedException {
    Thread.sleep(STEP_DURATION);

    return stepEffects()
      .updateState(currentState().withProgress("Analyzed the sources.", Instant.now()))
      .thenTransitionTo(ReportWorkflow::writeStep);
  }

  @StepName("write")
  private StepEffect writeStep() throws InterruptedException {
    Thread.sleep(STEP_DURATION);

    var report = "Report: " + currentState().topic() + "\n\nThis report has no findings.";

    return stepEffects()
      .updateState(
        currentState().withProgress("Wrote the report.", Instant.now()).withReport(report)
      )
      .thenEnd();
  }
}
