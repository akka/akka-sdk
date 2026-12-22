/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.agent

import scala.jdk.CollectionConverters.CollectionHasAsScala

import akka.annotation.InternalApi
import akka.javasdk.CommandException
import akka.javasdk.Metadata
import akka.javasdk.agent.Agent.StreamEffect
import akka.javasdk.agent.ContentLoader
import akka.javasdk.agent.MemoryProvider
import akka.javasdk.agent.ModelProvider
import akka.javasdk.agent.RemoteA2aAgent
import akka.javasdk.agent.RemoteMcpTools
import akka.javasdk.agent.UserMessage
import akka.javasdk.impl.effect.ErrorReplyImpl
import akka.javasdk.impl.effect.MessageReplyImpl
import akka.javasdk.impl.effect.NoSecondaryEffectImpl
import akka.javasdk.impl.effect.SecondaryEffectImpl

/**
 * INTERNAL API
 */
@InternalApi
private[javasdk] final class AgentStreamEffectImpl
    extends StreamEffect.Builder
    with StreamEffect.OnSuccessBuilder
    with StreamEffect {
  // note that it's using the same effects as AgentEffectImpl
  import BaseAgentEffectBuilder._

  private var _primaryEffect: PrimaryEffectImpl = NoPrimaryEffect
  private var _secondaryEffect: SecondaryEffectImpl = NoSecondaryEffectImpl

  def primaryEffect: PrimaryEffectImpl = _primaryEffect

  private def updateRequestModel(f: RequestModel => RequestModel): Unit = {
    _primaryEffect match {
      case NoPrimaryEffect =>
        _primaryEffect = f(RequestModel.empty)
      case req: RequestModel =>
        _primaryEffect = f(req)
    }
  }

  def secondaryEffect: SecondaryEffectImpl =
    _secondaryEffect

  override def reply(message: String): AgentStreamEffectImpl =
    reply(message, Metadata.EMPTY)

  override def reply(message: String, metadata: Metadata): AgentStreamEffectImpl = {
    _secondaryEffect = MessageReplyImpl(message, metadata)
    this.asInstanceOf[AgentStreamEffectImpl]
  }

  override def error(message: String): AgentStreamEffectImpl = {
    error(new CommandException(message))
  }

  override def error(commandException: CommandException): AgentStreamEffectImpl = {
    _secondaryEffect = ErrorReplyImpl(commandException)
    this.asInstanceOf[AgentStreamEffectImpl]
  }

  def hasError(): Boolean =
    _secondaryEffect.isInstanceOf[ErrorReplyImpl]

  override def model(provider: ModelProvider): StreamEffect.Builder = {
    updateRequestModel(_.withProvider(provider))
    this
  }

  override def systemMessage(message: String): StreamEffect.Builder = {
    updateRequestModel(_.copy(systemMessage = ConstantSystemMessage(message)))
    this
  }

  override def systemMessageFromTemplate(templateId: String): StreamEffect.Builder = {
    updateRequestModel(_.copy(systemMessage = TemplateSystemMessage(templateId, Seq.empty)))
    this
  }

  override def systemMessageFromTemplate(templateId: String, args: Object*): StreamEffect.Builder = {
    // A null array from Java arrives here as a null Seq.
    require(args ne null, "systemMessageFromTemplate args must not be null")
    updateRequestModel(_.copy(systemMessage = TemplateSystemMessage(templateId, args)))
    this
  }

  override def userMessage(message: String): StreamEffect.OnSuccessBuilder = {
    updateRequestModel(_.copy(userMessage = UserMessage.from(message)))
    this
  }

  override def userMessage(message: UserMessage): StreamEffect.OnSuccessBuilder = {
    updateRequestModel(_.copy(userMessage = message))
    this
  }

  override def memory(provider: MemoryProvider): StreamEffect.Builder = {
    updateRequestModel(_.withMemory(provider))
    this
  }

  override def mcpTools(tools: RemoteMcpTools, moreTools: RemoteMcpTools*): StreamEffect.Builder = {
    updateRequestModel(_.addMcpTools(tools +: moreTools))
    this
  }

  override def mcpTools(tools: java.util.List[RemoteMcpTools]): StreamEffect.Builder = {
    updateRequestModel(_.addMcpTools(tools.asScala.toSeq))
    this
  }

  override def a2aAgents(agent: RemoteA2aAgent, moreAgents: RemoteA2aAgent*): StreamEffect.Builder = {
    updateRequestModel(_.addA2aAgents(agent +: moreAgents))
    this
  }

  override def a2aAgents(agents: java.util.List[RemoteA2aAgent]): StreamEffect.Builder = {
    updateRequestModel(_.addA2aAgents(agents.asScala.toSeq))
    this
  }

  override def tools(tool: AnyRef, tools: AnyRef*): StreamEffect.Builder = {
    updateRequestModel(_.addTool(tool).addTools(tools))
    this
  }

  override def tools(toolInstancesOrClasses: java.util.List[AnyRef]): StreamEffect.Builder = {
    updateRequestModel(_.addTools(toolInstancesOrClasses.asScala.toSeq))
    this
  }

  override def contentLoader(loader: ContentLoader): StreamEffect.Builder = {
    updateRequestModel(_.withContentLoader(loader))
    this
  }

  override def thenReply(): AgentStreamEffectImpl =
    this.asInstanceOf[AgentStreamEffectImpl]

  override def thenReply(metadata: Metadata): AgentStreamEffectImpl = {
    updateRequestModel(_.copy(replyMetadata = metadata))
    this.asInstanceOf[AgentStreamEffectImpl]
  }

}
