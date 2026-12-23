/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package com.example;

import akka.javasdk.annotations.Component;
import akka.javasdk.workflow.Workflow;
import java.time.Duration;

@Component(id = "valid-workflow-timeout-handler")
public class ValidWorkflowTimeoutHandler extends Workflow<String> {

  public Effect<String> execute() {
    return effects()
        .pause(
            pauseSetting(Duration.ofSeconds(1))
                .onTimeout(ValidWorkflowTimeoutHandler::onPauseTimeout, "expired"))
        .thenReply("ok");
  }

  public TimeoutEffect onPauseTimeout(String state) {
    return endWith(state, "timeout");
  }

  private TimeoutEffect endWith(String state, String reason) {
    return timeoutEffects().updateState(state).thenEnd(reason);
  }
}
