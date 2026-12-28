/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package com.example;

import akka.javasdk.annotations.Component;
import akka.javasdk.workflow.Workflow;

@Component(id = "workflow-timeout-handler-two-args")
public class WorkflowTimeoutHandlerTwoArgs extends Workflow<String> {

  public Effect<String> execute() {
    return effects().reply("ok");
  }

  // Timeout handler with 2 arguments - not allowed
  public TimeoutEffect onPauseTimeout(String state, int i) {
    return timeoutEffects().thenEnd();
  }
}
