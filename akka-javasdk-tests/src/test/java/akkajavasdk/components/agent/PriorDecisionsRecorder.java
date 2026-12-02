/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import akka.javasdk.agent.AgentResponseGuardrail;
import akka.javasdk.agent.Decision;
import akka.javasdk.agent.Guardrail.PriorDecision;
import akka.javasdk.agent.Guardrail.PriorDecision.Boundary;
import akka.javasdk.agent.ModelCallGuardrail;
import akka.javasdk.agent.ToolCallGuardrail;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

// Guardrails that allow every call and record the prior decisions they saw, per session.
public class PriorDecisionsRecorder {

  public record Evaluation(
      Boundary boundary, Optional<String> toolCallId, List<PriorDecision> priorDecisions) {}

  public static final Map<String, List<Evaluation>> evaluationsBySession =
      new ConcurrentHashMap<>();

  private static void record(String sessionId, Evaluation evaluation) {
    evaluationsBySession
        .computeIfAbsent(sessionId, id -> new CopyOnWriteArrayList<>())
        .add(evaluation);
  }

  public static class ModelGuard implements ModelCallGuardrail {

    @Override
    public Decision decide(CallContext ctx) {
      record(
          ctx.sessionId(),
          new Evaluation(Boundary.BEFORE_MODEL_CALL, Optional.empty(), ctx.priorDecisions()));
      return new Decision.Allow();
    }
  }

  public static class ToolGuard implements ToolCallGuardrail {

    @Override
    public Decision decide(CallContext ctx) {
      record(
          ctx.sessionId(),
          new Evaluation(
              Boundary.BEFORE_TOOL_CALL, Optional.of(ctx.toolCallId()), ctx.priorDecisions()));
      return new Decision.Allow();
    }
  }

  public static class ResponseGuard implements AgentResponseGuardrail {

    @Override
    public Decision decide(CallContext ctx) {
      record(
          ctx.sessionId(),
          new Evaluation(Boundary.BEFORE_AGENT_RESPONSE, Optional.empty(), ctx.priorDecisions()));
      return new Decision.Allow();
    }
  }
}
