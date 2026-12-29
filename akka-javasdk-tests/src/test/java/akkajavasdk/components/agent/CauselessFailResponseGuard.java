/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import akka.javasdk.agent.AgentResponseGuardrail;
import akka.javasdk.agent.Decision;
import akka.javasdk.agent.GuardrailContext;

public class CauselessFailResponseGuard implements AgentResponseGuardrail {
  private final String errorMessage;

  public CauselessFailResponseGuard(GuardrailContext context) {
    this.errorMessage = context.config().getString("error-message");
  }

  @Override
  public Decision decide(CallContext ctx) {
    return new Decision.Fail(errorMessage);
  }
}
