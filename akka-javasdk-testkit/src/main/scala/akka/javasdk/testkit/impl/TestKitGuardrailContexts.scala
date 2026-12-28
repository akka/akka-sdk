/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit.impl

import java.util

import scala.jdk.CollectionConverters._

import akka.annotation.InternalApi
import akka.javasdk.Tracing
import akka.javasdk.agent.AgentResponseGuardrail
import akka.javasdk.agent.ClassifierClient
import akka.javasdk.agent.Guardrail.Message
import akka.javasdk.agent.Guardrail.PriorDecision
import akka.javasdk.agent.GuardrailContext
import akka.javasdk.agent.ModelCallGuardrail
import akka.javasdk.agent.ToolCallGuardrail
import com.typesafe.config.Config

/**
 * INTERNAL API
 *
 * A [[GuardrailContext]] for use in the [[akka.javasdk.testkit.GuardrailTestKit]].
 */
@InternalApi
private[testkit] final class TestKitGuardrailContext(
    override val name: String,
    override val config: Config,
    classifierClientOrNull: ClassifierClient)
    extends GuardrailContext {

  override def classifierClient(): ClassifierClient = {
    if (classifierClientOrNull == null)
      throw new UnsupportedOperationException(
        s"Guardrail [$name] has no classifier client. Pass one to GuardrailTestKit.guardrailContext.")
    classifierClientOrNull
  }
}

/**
 * INTERNAL API
 */
@InternalApi
private[testkit] final class TestKitModelCallContext(
    override val agentId: String,
    override val sessionId: String,
    override val modelName: String,
    override val systemMessage: String,
    override val messages: util.List[Message],
    override val priorDecisions: util.List[PriorDecision])
    extends ModelCallGuardrail.CallContext {

  override val newMessages: util.List[Message] = {
    val all = messages.asScala
    util.List.copyOf(all.drop(all.lastIndexWhere(_.isInstanceOf[Message.AiMessage]) + 1).asJava)
  }

  override def tracing(): Tracing = TestKitTracing
}

/**
 * INTERNAL API
 */
@InternalApi
private[testkit] final class TestKitToolCallContext(
    override val agentId: String,
    override val sessionId: String,
    override val toolName: String,
    override val toolCallId: String,
    override val arguments: String,
    override val origin: ToolCallGuardrail.ToolOrigin,
    override val priorDecisions: util.List[PriorDecision])
    extends ToolCallGuardrail.CallContext {

  override def tracing(): Tracing = TestKitTracing
}

/**
 * INTERNAL API
 */
@InternalApi
private[testkit] final class TestKitAgentResponseContext(
    override val agentId: String,
    override val sessionId: String,
    override val modelName: String,
    override val reply: Message.AiMessage,
    override val priorDecisions: util.List[PriorDecision])
    extends AgentResponseGuardrail.CallContext {

  override def tracing(): Tracing = TestKitTracing
}
