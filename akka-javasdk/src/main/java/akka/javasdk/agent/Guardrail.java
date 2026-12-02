/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.agent;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Guardrails can protect against harmful inputs and outputs to/from model and tool calls.
 *
 * <p>A Guardrail needs to implement exactly one of {@link ToolCallGuardrail}, {@link
 * ModelCallGuardrail} or {@link AgentResponseGuardrail}, which extend this interface, and have a
 * public constructor optionally taking a {@link GuardrailContext} parameter (the guardrail's
 * configured name and config section).
 *
 * <p>Guardrails are enabled for agents with configuration, see agent documentation.
 */
@SuppressWarnings("removal")
public sealed interface Guardrail
    permits TextGuardrail, ToolCallGuardrail, ModelCallGuardrail, AgentResponseGuardrail {

  /**
   * The result of the guardrail evaluation.
   *
   * @param passed true if the text passed the guardrail evaluation
   * @param explanation reason for the decision, especially when it didn't pass
   * @deprecated Use {@link Decision} from {@link ToolCallGuardrail}, {@link ModelCallGuardrail} or
   *     {@link AgentResponseGuardrail}.
   */
  @Deprecated(since = "3.7.0", forRemoval = true)
  record Result(boolean passed, String explanation) {
    public static final Result OK = new Result(true, "");
  }

  /**
   * Thrown when an enforcing guardrail stops the call. Match a subclass to tell a denial from a
   * failure.
   */
  abstract sealed class GuardrailException extends RuntimeException
      permits GuardrailDeniedException, GuardrailFailedException {

    GuardrailException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** Thrown when an enforcing guardrail denied the call. */
  final class GuardrailDeniedException extends GuardrailException {

    public GuardrailDeniedException(String message) {
      super(message, null);
    }
  }

  /**
   * Thrown when an enforcing guardrail with {@code fail-mode = fail-closed} could not decide. The
   * cause is the guardrail's exception, or {@code null} when it gave none.
   */
  final class GuardrailFailedException extends GuardrailException {

    public GuardrailFailedException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * A message in the conversation a guardrail inspects, carrying its origin: what the user said,
   * what the model replied (and which tools it requested), and what a tool returned. An inline
   * image or PDF, or one that the runtime loads, arrives as a {@link
   * MessageContent.DataMessageContent}. An image or PDF that the model fetches itself arrives as
   * its URI. Session memory stores an inline image or PDF as the text {@code [image]} or {@code
   * [pdf]}, and a message read from session memory carries that text.
   */
  sealed interface Message {

    /** A user-authored message. */
    record UserMessage(List<MessageContent> contents) implements Message {}

    /**
     * A model reply with its text, requested tool calls, thinking, and provider attributes.
     *
     * @param thinking the model's thinking, never null, but empty when the model returns none
     * @param attributes values that the model provider sets, never null, but empty when the model
     *     provider sets none. The keys and the value types are provider-specific.
     */
    record AiMessage(
        String text,
        List<ToolCallRequest> toolCallRequests,
        Optional<String> thinking,
        Map<String, Object> attributes)
        implements Message {

      public AiMessage(String text, List<ToolCallRequest> toolCallRequests) {
        this(text, toolCallRequests, Optional.empty(), Map.of());
      }

      /**
       * A tool call the model requested: its id, tool name, and raw arguments. The id is never
       * null, but it is empty when the model provider does not assign one.
       */
      public static final record ToolCallRequest(String id, String name, String arguments) {}
    }

    /**
     * The result a tool returned for a requested tool call. The id is never null, but it is empty
     * when the model provider does not assign one.
     *
     * @param isError true when the MCP server reported the result as an error, or when the runtime
     *     turned a failed tool call into an error result for the model.
     */
    record ToolCallResponse(String id, String name, List<MessageContent> contents, boolean isError)
        implements Message {

      public ToolCallResponse(String id, String name, List<MessageContent> contents) {
        this(id, name, contents, false);
      }
    }
  }

  /**
   * A decision that a guardrail made at an earlier evaluation point of the same interaction. An
   * interaction is one agent request, or one model loop run of an autonomous agent.
   *
   * @param name the configured name of the guardrail
   * @param category the configured category of the guardrail
   * @param boundary the evaluation point of the decision
   * @param decision the decision of the guardrail. A {@link Decision.Fail} has a {@code null}
   *     cause.
   * @param reportOnly true when the guardrail has {@code report-only = true}
   * @param toolCall the tool call of a decision before a tool call, or before the message of a
   *     {@code broadcast}, {@code direct}, or {@code submit_turn} tool call. Empty otherwise.
   */
  record PriorDecision(
      String name,
      String category,
      Boundary boundary,
      Decision decision,
      boolean reportOnly,
      Optional<ToolCall> toolCall) {

    public PriorDecision {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(category, "category");
      Objects.requireNonNull(boundary, "boundary");
      Objects.requireNonNull(decision, "decision");
      Objects.requireNonNull(toolCall, "toolCall");
    }

    /** The evaluation point of a prior decision. */
    public enum Boundary {
      /** Before a model call. */
      BEFORE_MODEL_CALL,

      /** Before a tool call. */
      BEFORE_TOOL_CALL,

      /**
       * Before the final agent reply, or before the message of a {@code broadcast}, {@code direct},
       * or {@code submit_turn} tool call.
       */
      BEFORE_AGENT_RESPONSE,

      /** A boundary that this version of the SDK does not know. */
      UNKNOWN
    }

    /**
     * The tool call of a prior decision.
     *
     * @param toolCallId the id of the tool call. Never null, but empty when the model gave none.
     * @param toolName the name of the tool. For an MCP tool, the name on the MCP server.
     * @param origin where the tool runs
     */
    public record ToolCall(
        String toolCallId, String toolName, ToolCallGuardrail.ToolOrigin origin) {

      public ToolCall {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(origin, "origin");
      }
    }
  }
}
