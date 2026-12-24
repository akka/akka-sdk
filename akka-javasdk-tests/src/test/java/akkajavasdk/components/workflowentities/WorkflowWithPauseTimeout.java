/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.workflowentities;

import static akka.Done.done;

import akka.Done;
import akka.javasdk.annotations.Component;
import akka.javasdk.workflow.Workflow;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

@Component(id = "workflow-with-pause-timeout")
public class WorkflowWithPauseTimeout extends Workflow<String> {

  public enum Scenario {
    END,
    STEP,
    DELETE,
    PAUSE_AGAIN,
    INPUT,
    ERROR,
    NOT_PUBLIC
  }

  private static final ConcurrentHashMap<String, Integer> failingCalls = new ConcurrentHashMap<>();

  public Effect<Done> start(Scenario scenario) {
    return effects().updateState("paused").pause(settingsFor(scenario)).thenReply(done());
  }

  public ReadOnlyEffect<String> get() {
    return effects().reply(isDeleted() ? "deleted" : currentState());
  }

  private PauseSettings settingsFor(Scenario scenario) {
    var settings = pauseSetting(Duration.ofMillis(20));

    return switch (scenario) {
      case END -> settings.onTimeout(WorkflowWithPauseTimeout::endOnTimeout);
      case STEP -> settings.onTimeout(WorkflowWithPauseTimeout::transitionOnTimeout);
      case DELETE -> settings.onTimeout(WorkflowWithPauseTimeout::deleteOnTimeout);
      case PAUSE_AGAIN -> settings.onTimeout(WorkflowWithPauseTimeout::pauseAgainOnTimeout);
      case INPUT -> settings.onTimeout(WorkflowWithPauseTimeout::endWithInputOnTimeout, "input");
      case ERROR -> settings.onTimeout(WorkflowWithPauseTimeout::failOnceOnTimeout);
      case NOT_PUBLIC -> settings.onTimeout(WorkflowWithPauseTimeout::notPublicOnTimeout);
    };
  }

  public TimeoutEffect endOnTimeout() {
    return timeoutEffects().updateState("ended").thenEnd();
  }

  public TimeoutEffect transitionOnTimeout() {
    return timeoutEffects()
        .thenTransitionTo(WorkflowWithPauseTimeout::endStep)
        .withInput("ended by step");
  }

  public TimeoutEffect deleteOnTimeout() {
    return timeoutEffects().thenDelete();
  }

  public TimeoutEffect pauseAgainOnTimeout() {
    return timeoutEffects()
        .updateState("paused again")
        .thenPause(
            pauseSetting(Duration.ofMillis(20))
                .onTimeout(
                    WorkflowWithPauseTimeout::endWithInputOnTimeout, "ended by second timeout"));
  }

  public TimeoutEffect endWithInputOnTimeout(String newState) {
    return timeoutEffects().updateState(newState).thenEnd();
  }

  public TimeoutEffect failOnceOnTimeout() {
    var calls = failingCalls.merge(commandContext().workflowId(), 1, Integer::sum);

    if (calls == 1) {
      return timeoutEffects().error("not now");
    } else {
      return timeoutEffects().updateState("ended after " + calls + " calls").thenEnd();
    }
  }

  TimeoutEffect notPublicOnTimeout() {
    return timeoutEffects().thenEnd();
  }

  private StepEffect endStep(String newState) {
    return stepEffects().updateState(newState).thenEnd();
  }
}
