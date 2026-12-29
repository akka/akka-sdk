/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package com.example;

import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.FunctionTool;
import akka.javasdk.workflow.Workflow;

@Component(id = "workflow-with-function-tool-on-timeout-effect")
public class WorkflowWithFunctionToolOnTimeoutEffect extends Workflow<String> {

  @FunctionTool(description = "This should not be allowed on TimeoutEffect")
  public TimeoutEffect onPauseTimeout() {
    return timeoutEffects().thenEnd();
  }

  public Effect<String> execute() {
    return effects().reply("ok");
  }
}
