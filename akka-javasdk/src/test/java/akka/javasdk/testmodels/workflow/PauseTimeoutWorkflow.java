/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testmodels.workflow;

import akka.javasdk.annotations.Component;
import akka.javasdk.workflow.Workflow;
import java.time.Duration;

@Component(id = "pause-timeout-workflow")
public class PauseTimeoutWorkflow extends Workflow<String> {

  public PauseSettings settingsWithHandler() {
    return pauseSetting(Duration.ofSeconds(5))
        .reason("waiting")
        .onTimeout(PauseTimeoutWorkflow::endOnTimeout);
  }

  public PauseSettings settingsWithHandlerAndInput() {
    return pauseSetting(Duration.ofSeconds(5))
        .reason("waiting")
        .onTimeout(PauseTimeoutWorkflow::updateOnTimeout, 42);
  }

  public TimeoutEffect endOnTimeout() {
    return timeoutEffects().thenEnd();
  }

  public TimeoutEffect updateOnTimeout(int input) {
    return timeoutEffects().updateState("input-" + input).thenEnd();
  }

  public TimeoutEffect transitionOnTimeout() {
    return timeoutEffects().thenTransitionTo(PauseTimeoutWorkflow::step);
  }

  public TimeoutEffect transitionWithInputOnTimeout() {
    return timeoutEffects()
        .updateState("expired")
        .thenTransitionTo(PauseTimeoutWorkflow::stepWithInput)
        .withInput("abc");
  }

  public TimeoutEffect pauseAgainOnTimeout() {
    return timeoutEffects().thenPause(settingsWithHandlerAndInput());
  }

  private StepEffect step() {
    return stepEffects().thenEnd();
  }

  private StepEffect stepWithInput(String input) {
    return stepEffects().thenEnd();
  }
}
