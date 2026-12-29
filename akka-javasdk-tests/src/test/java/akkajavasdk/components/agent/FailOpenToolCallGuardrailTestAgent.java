/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import akka.javasdk.agent.Agent;
import akka.javasdk.agent.Guardrail;
import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.FunctionTool;
import java.util.concurrent.atomic.AtomicInteger;

@Component(id = "fail-open-tool-call-guardrail-test-agent")
public class FailOpenToolCallGuardrailTestAgent extends Agent {
  public record SomeResponse(String response) {}

  public static final AtomicInteger toolCalls = new AtomicInteger();

  public Effect<SomeResponse> ask(String question) {
    return effects()
        .systemMessage("You are a helpful assistant")
        .userMessage(question)
        .map(SomeResponse::new)
        .onFailure(
            cause -> {
              return switch (cause) {
                case Guardrail.GuardrailFailedException e -> new SomeResponse(e.getMessage());
                case RuntimeException e -> throw e;
                default -> throw new RuntimeException(cause);
              };
            })
        .thenReply();
  }

  @FunctionTool(description = "Returns today's date")
  private String getDateOfToday() {
    toolCalls.incrementAndGet();
    return "2025-01-01";
  }
}
