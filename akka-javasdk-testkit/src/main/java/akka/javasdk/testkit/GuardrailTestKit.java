/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit;

import akka.javasdk.agent.AgentResponseGuardrail;
import akka.javasdk.agent.ClassifierClient;
import akka.javasdk.agent.Guardrail.Message;
import akka.javasdk.agent.Guardrail.PriorDecision;
import akka.javasdk.agent.GuardrailContext;
import akka.javasdk.agent.ModelCallGuardrail;
import akka.javasdk.agent.ToolCallGuardrail;
import akka.javasdk.testkit.impl.TestKitAgentResponseContext;
import akka.javasdk.testkit.impl.TestKitGuardrailContext;
import akka.javasdk.testkit.impl.TestKitModelCallContext;
import akka.javasdk.testkit.impl.TestKitToolCallContext;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import java.util.List;
import java.util.Objects;

/**
 * Builds the contexts that a guardrail receives, for unit testing a {@link ModelCallGuardrail},
 * {@link ToolCallGuardrail} or {@link AgentResponseGuardrail} in isolation.
 *
 * <p>Build the guardrail with a {@link GuardrailContext} from {@link #guardrailContext}. Then call
 * its {@code decide} method with a call context from {@link #modelCall()}, {@link #toolCall} or
 * {@link #agentResponse}, and assert on the returned {@link akka.javasdk.agent.Decision}.
 */
public final class GuardrailTestKit {

  /** The agent id of a call context that sets none. */
  public static final String DEFAULT_AGENT_ID = "test-agent";

  /** The session id of a call context that sets none. */
  public static final String DEFAULT_SESSION_ID = "test-session";

  /** The model name of a call context that sets none. */
  public static final String DEFAULT_MODEL_NAME = "test-model";

  private GuardrailTestKit() {}

  /**
   * A guardrail context with an empty config. Its {@code classifierClient()} throws {@link
   * UnsupportedOperationException}.
   *
   * @param name the configured name of the guardrail
   */
  public static GuardrailContext guardrailContext(String name) {
    return guardrailContext(name, ConfigFactory.empty());
  }

  /**
   * A guardrail context with the given config. Its {@code classifierClient()} throws {@link
   * UnsupportedOperationException}.
   *
   * @param name the configured name of the guardrail
   * @param config the config section of the guardrail
   */
  public static GuardrailContext guardrailContext(String name, Config config) {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(config, "config");
    return new TestKitGuardrailContext(name, config, null);
  }

  /**
   * A guardrail context with the given config and classifier client.
   *
   * @param name the configured name of the guardrail
   * @param config the config section of the guardrail
   * @param classifierClient the client that the guardrail uses, such as {@link
   *     TestKit#getClassifierClient()}
   */
  public static GuardrailContext guardrailContext(
      String name, Config config, ClassifierClient classifierClient) {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(config, "config");
    Objects.requireNonNull(classifierClient, "classifierClient");
    return new TestKitGuardrailContext(name, config, classifierClient);
  }

  /** A builder of a model call context with no messages and no prior decisions. */
  public static ModelCallContextBuilder modelCall() {
    return new ModelCallContextBuilder(
        DEFAULT_AGENT_ID, DEFAULT_SESSION_ID, DEFAULT_MODEL_NAME, "", List.of(), List.of());
  }

  /**
   * A builder of a tool call context for a function tool, with an empty tool call id and no prior
   * decisions.
   *
   * @param toolName the name of the tool
   * @param arguments the raw JSON arguments of the tool call
   */
  public static ToolCallContextBuilder toolCall(String toolName, String arguments) {
    Objects.requireNonNull(toolName, "toolName");
    Objects.requireNonNull(arguments, "arguments");
    return new ToolCallContextBuilder(
        DEFAULT_AGENT_ID,
        DEFAULT_SESSION_ID,
        toolName,
        "",
        arguments,
        new ToolCallGuardrail.ToolOrigin.FunctionTool(),
        List.of());
  }

  /**
   * A builder of an agent response context with no prior decisions.
   *
   * @param reply the reply text
   */
  public static AgentResponseContextBuilder agentResponse(String reply) {
    Objects.requireNonNull(reply, "reply");
    return agentResponse(new Message.AiMessage(reply, List.of()));
  }

  /**
   * A builder of an agent response context with no prior decisions.
   *
   * @param reply the reply, without tool call requests
   */
  public static AgentResponseContextBuilder agentResponse(Message.AiMessage reply) {
    Objects.requireNonNull(reply, "reply");
    return new AgentResponseContextBuilder(
        DEFAULT_AGENT_ID, DEFAULT_SESSION_ID, DEFAULT_MODEL_NAME, reply, List.of());
  }

  /** An immutable builder of a {@link ModelCallGuardrail.CallContext}. */
  public static final class ModelCallContextBuilder {

    private final String agentId;
    private final String sessionId;
    private final String modelName;
    private final String systemMessage;
    private final List<Message> messages;
    private final List<PriorDecision> priorDecisions;

    private ModelCallContextBuilder(
        String agentId,
        String sessionId,
        String modelName,
        String systemMessage,
        List<Message> messages,
        List<PriorDecision> priorDecisions) {
      this.agentId = agentId;
      this.sessionId = sessionId;
      this.modelName = modelName;
      this.systemMessage = systemMessage;
      this.messages = messages;
      this.priorDecisions = priorDecisions;
    }

    public ModelCallContextBuilder withAgentId(String agentId) {
      Objects.requireNonNull(agentId, "agentId");
      return new ModelCallContextBuilder(
          agentId, sessionId, modelName, systemMessage, messages, priorDecisions);
    }

    public ModelCallContextBuilder withSessionId(String sessionId) {
      Objects.requireNonNull(sessionId, "sessionId");
      return new ModelCallContextBuilder(
          agentId, sessionId, modelName, systemMessage, messages, priorDecisions);
    }

    public ModelCallContextBuilder withModelName(String modelName) {
      Objects.requireNonNull(modelName, "modelName");
      return new ModelCallContextBuilder(
          agentId, sessionId, modelName, systemMessage, messages, priorDecisions);
    }

    public ModelCallContextBuilder withSystemMessage(String systemMessage) {
      Objects.requireNonNull(systemMessage, "systemMessage");
      return new ModelCallContextBuilder(
          agentId, sessionId, modelName, systemMessage, messages, priorDecisions);
    }

    /**
     * Sets all messages entering the model call, oldest first. {@code newMessages()} holds the
     * messages after the last {@link Message.AiMessage}.
     */
    public ModelCallContextBuilder withMessages(List<Message> messages) {
      return new ModelCallContextBuilder(
          agentId, sessionId, modelName, systemMessage, List.copyOf(messages), priorDecisions);
    }

    /** Sets the decisions of earlier evaluation points, oldest first. */
    public ModelCallContextBuilder withPriorDecisions(List<PriorDecision> priorDecisions) {
      return new ModelCallContextBuilder(
          agentId, sessionId, modelName, systemMessage, messages, List.copyOf(priorDecisions));
    }

    public ModelCallGuardrail.CallContext build() {
      return new TestKitModelCallContext(
          agentId, sessionId, modelName, systemMessage, messages, priorDecisions);
    }
  }

  /** An immutable builder of a {@link ToolCallGuardrail.CallContext}. */
  public static final class ToolCallContextBuilder {

    private final String agentId;
    private final String sessionId;
    private final String toolName;
    private final String toolCallId;
    private final String arguments;
    private final ToolCallGuardrail.ToolOrigin origin;
    private final List<PriorDecision> priorDecisions;

    private ToolCallContextBuilder(
        String agentId,
        String sessionId,
        String toolName,
        String toolCallId,
        String arguments,
        ToolCallGuardrail.ToolOrigin origin,
        List<PriorDecision> priorDecisions) {
      this.agentId = agentId;
      this.sessionId = sessionId;
      this.toolName = toolName;
      this.toolCallId = toolCallId;
      this.arguments = arguments;
      this.origin = origin;
      this.priorDecisions = priorDecisions;
    }

    public ToolCallContextBuilder withAgentId(String agentId) {
      Objects.requireNonNull(agentId, "agentId");
      return new ToolCallContextBuilder(
          agentId, sessionId, toolName, toolCallId, arguments, origin, priorDecisions);
    }

    public ToolCallContextBuilder withSessionId(String sessionId) {
      Objects.requireNonNull(sessionId, "sessionId");
      return new ToolCallContextBuilder(
          agentId, sessionId, toolName, toolCallId, arguments, origin, priorDecisions);
    }

    public ToolCallContextBuilder withToolCallId(String toolCallId) {
      Objects.requireNonNull(toolCallId, "toolCallId");
      return new ToolCallContextBuilder(
          agentId, sessionId, toolName, toolCallId, arguments, origin, priorDecisions);
    }

    public ToolCallContextBuilder withOrigin(ToolCallGuardrail.ToolOrigin origin) {
      Objects.requireNonNull(origin, "origin");
      return new ToolCallContextBuilder(
          agentId, sessionId, toolName, toolCallId, arguments, origin, priorDecisions);
    }

    /** Sets the decisions of earlier evaluation points, oldest first. */
    public ToolCallContextBuilder withPriorDecisions(List<PriorDecision> priorDecisions) {
      return new ToolCallContextBuilder(
          agentId, sessionId, toolName, toolCallId, arguments, origin, List.copyOf(priorDecisions));
    }

    public ToolCallGuardrail.CallContext build() {
      return new TestKitToolCallContext(
          agentId, sessionId, toolName, toolCallId, arguments, origin, priorDecisions);
    }
  }

  /** An immutable builder of an {@link AgentResponseGuardrail.CallContext}. */
  public static final class AgentResponseContextBuilder {

    private final String agentId;
    private final String sessionId;
    private final String modelName;
    private final Message.AiMessage reply;
    private final List<PriorDecision> priorDecisions;

    private AgentResponseContextBuilder(
        String agentId,
        String sessionId,
        String modelName,
        Message.AiMessage reply,
        List<PriorDecision> priorDecisions) {
      this.agentId = agentId;
      this.sessionId = sessionId;
      this.modelName = modelName;
      this.reply = reply;
      this.priorDecisions = priorDecisions;
    }

    public AgentResponseContextBuilder withAgentId(String agentId) {
      Objects.requireNonNull(agentId, "agentId");
      return new AgentResponseContextBuilder(agentId, sessionId, modelName, reply, priorDecisions);
    }

    public AgentResponseContextBuilder withSessionId(String sessionId) {
      Objects.requireNonNull(sessionId, "sessionId");
      return new AgentResponseContextBuilder(agentId, sessionId, modelName, reply, priorDecisions);
    }

    public AgentResponseContextBuilder withModelName(String modelName) {
      Objects.requireNonNull(modelName, "modelName");
      return new AgentResponseContextBuilder(agentId, sessionId, modelName, reply, priorDecisions);
    }

    /** Sets the decisions of earlier evaluation points, oldest first. */
    public AgentResponseContextBuilder withPriorDecisions(List<PriorDecision> priorDecisions) {
      return new AgentResponseContextBuilder(
          agentId, sessionId, modelName, reply, List.copyOf(priorDecisions));
    }

    public AgentResponseGuardrail.CallContext build() {
      return new TestKitAgentResponseContext(agentId, sessionId, modelName, reply, priorDecisions);
    }
  }
}
