/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.agent

import java.net.URI
import java.time.Instant
import java.util.concurrent.TimeUnit

import scala.annotation.nowarn
import scala.annotation.tailrec
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.Duration
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters.JavaDurationOps
import scala.jdk.OptionConverters.RichOption
import scala.jdk.OptionConverters.RichOptional
import scala.util.Failure
import scala.util.Try
import scala.util.control.NonFatal

import akka.actor.typed.ActorSystem
import akka.annotation.InternalApi
import akka.http.javadsl.model.{ HttpHeader => JavaHttpHeader }
import akka.http.scaladsl.model.HttpHeader
import akka.javasdk.CommandException
import akka.javasdk.DependencyProvider
import akka.javasdk.Metadata
import akka.javasdk.SanitizerException
import akka.javasdk.Tracing
import akka.javasdk.agent
import akka.javasdk.agent.MessageContent.ImageMessageContent
import akka.javasdk.agent.MessageContent.ImageUrlMessageContent
import akka.javasdk.agent.MessageContent.PdfUrlMessageContent
import akka.javasdk.agent.SessionMessage.AiMessage
import akka.javasdk.agent.SessionMessage.MultimodalUserMessage
import akka.javasdk.agent.SessionMessage.TokenUsage
import akka.javasdk.agent.SessionMessage.ToolCallRequest
import akka.javasdk.agent.SessionMessage.ToolCallResponse
import akka.javasdk.agent.SessionMessage.UserMessage
import akka.javasdk.agent._
import akka.javasdk.client.ComponentClient
import akka.javasdk.impl.AbstractContext
import akka.javasdk.impl.ComponentDescriptor
import akka.javasdk.impl.ErrorHandling.BadRequestException
import akka.javasdk.impl.ForwardCompat.knownOr
import akka.javasdk.impl.HandlerNotFoundException
import akka.javasdk.impl.JsonSchema
import akka.javasdk.impl.MetadataImpl
import akka.javasdk.impl.agent.BaseAgentEffectBuilder.ConstantSystemMessage
import akka.javasdk.impl.agent.BaseAgentEffectBuilder.NoPrimaryEffect
import akka.javasdk.impl.agent.BaseAgentEffectBuilder.RequestModel
import akka.javasdk.impl.agent.BaseAgentEffectBuilder.TemplateSystemMessage
import akka.javasdk.impl.agent.GuardrailProvider.AgentGuardrails
import akka.javasdk.impl.agent.SessionMemoryClient.MemorySettings
import akka.javasdk.impl.effect.ErrorReplyImpl
import akka.javasdk.impl.effect.MessageReplyImpl
import akka.javasdk.impl.effect.NoSecondaryEffectImpl
import akka.javasdk.impl.reflection.Reflect
import akka.javasdk.impl.serialization.Serializer
import akka.javasdk.impl.telemetry.SpanTracingImpl
import akka.javasdk.impl.telemetry.Telemetry
import akka.runtime.sdk.spi.BytesPayload
import akka.runtime.sdk.spi.EventLogClient
import akka.runtime.sdk.spi.RegionInfo
import akka.runtime.sdk.spi.SpiAgent
import akka.runtime.sdk.spi.SpiAgent.ContentLoadingFailure
import akka.runtime.sdk.spi.SpiAgent.ContextMessage
import akka.runtime.sdk.spi.SpiAgent.GuardrailFailure
import akka.runtime.sdk.spi.SpiAgent.ImageLoadingFailure
import akka.runtime.sdk.spi.SpiAgent.InternalFailure
import akka.runtime.sdk.spi.SpiAgent.LoadableMessageContent
import akka.runtime.sdk.spi.SpiAgent.McpToolCallExecutionFailure
import akka.runtime.sdk.spi.SpiAgent.ModelFailure
import akka.runtime.sdk.spi.SpiAgent.OutputParsingFailure
import akka.runtime.sdk.spi.SpiAgent.RateLimitFailure
import akka.runtime.sdk.spi.SpiAgent.SanitizerFailure
import akka.runtime.sdk.spi.SpiAgent.TimeoutFailure
import akka.runtime.sdk.spi.SpiAgent.ToolCallExecutionFailure
import akka.runtime.sdk.spi.SpiAgent.ToolCallLimitReachedFailure
import akka.runtime.sdk.spi.SpiAgent.UnsupportedFeatureFailure
import akka.runtime.sdk.spi.SpiAgent.{ AgentException => SpiAgentException }
import akka.runtime.sdk.spi.SpiMetadata
import akka.stream.Materializer
import akka.stream.SystemMaterializer
import akka.util.ByteString
import com.typesafe.config.Config
import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigUtil
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.{ Context => OtelContext }
import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 */
@InternalApi
private[impl] object AgentImpl {

  /** The exception that the code of the service sees for a failure from the runtime. */
  @nowarn("msg=deprecated")
  private[impl] def toSdkException(thw: Throwable): Throwable = thw match {
    case exc: SpiAgentException =>
      knownOr[Throwable](new RuntimeException(exc.getMessage, exc.cause)) {
        exc.reason match {
          case ModelFailure              => new ModelException(exc.getMessage)
          case RateLimitFailure          => new RateLimitException(exc.getMessage)
          case TimeoutFailure            => new ModelTimeoutException(exc.getMessage)
          case UnsupportedFeatureFailure => new UnsupportedFeatureException(exc.getMessage)
          case InternalFailure           => new InternalServerException(exc.getMessage)

          case ToolCallLimitReachedFailure => new ToolCallLimitReachedException(exc.getMessage)
          case reason: ToolCallExecutionFailure =>
            new ToolCallExecutionException(exc.getMessage, reason.toolName, exc.cause)
          case reason: McpToolCallExecutionFailure =>
            new McpToolCallExecutionException(
              exc.getMessage,
              reason.toolName,
              reason.endpoint,
              reason.serverName.toJava,
              exc.cause)

          case reason: GuardrailFailure if reason.evaluationFailed =>
            new Guardrail.GuardrailFailedException(reason.explanation, exc.cause)
          case reason: GuardrailFailure =>
            new Guardrail.GuardrailDeniedException(reason.explanation)

          case reason: SanitizerFailure =>
            new SanitizerException(exc.getMessage, reason.sanitizerName, exc.cause)

          case _: ImageLoadingFailure =>
            new RuntimeException(exc.getMessage, exc.cause)

          case _: ContentLoadingFailure =>
            new RuntimeException(exc.getMessage, exc.cause)

          // this is expected to be a JsonParsingException, we give it as is to users
          case OutputParsingFailure => exc.cause

        }
      }
    case other => other // unknown and thus unmapped
  }

  private val log = LoggerFactory.getLogger(classOf[AgentImpl])

  private[impl] class AgentContextImpl(
      override val sessionId: String,
      regionInfo: RegionInfo,
      override val metadata: Metadata,
      val telemetryContext: Option[OtelContext],
      tracerFactory: () => Tracer)
      extends AbstractContext(regionInfo)
      with AgentContext {
    override def tracing(): Tracing = new SpanTracingImpl(telemetryContext, tracerFactory)
  }

  /**
   * The configuration section that a `ModelProvider.fromConfig` path selects. An empty path means the section named by
   * `akka.javasdk.agent.model-provider`, and a name without a dot is looked up under `akka.javasdk.agent`.
   */
  private[impl] def resolveModelProviderConfigPath(config: Config, configPath: String): String = {
    val actualPath =
      if (configPath == "")
        config.getString("akka.javasdk.agent.model-provider")
      else
        configPath

    if (actualPath == "")
      throw new IllegalArgumentException(
        s"You must define model provider configuration in [akka.javasdk.agent.model-provider]")

    if (config.hasPath(actualPath))
      actualPath
    else if (!actualPath.contains('.') && config.hasPath("akka.javasdk.agent." + actualPath))
      "akka.javasdk.agent." + actualPath
    else
      throw new IllegalArgumentException(s"Undefined model provider configuration [$actualPath]")
  }

  def modelProviderFromConfig(config: Config, configPath: String, componentId: String)(implicit
      system: ActorSystem[_]): ModelProvider =
    modelProviderFromResolvedConfig(config, resolveModelProviderConfigPath(config, configPath), componentId)

  /** Builds the provider from the section at `resolvedConfigPath`, a path from `resolveModelProviderConfigPath`. */
  private def modelProviderFromResolvedConfig(config: Config, resolvedConfigPath: String, componentId: String)(implicit
      system: ActorSystem[_]): ModelProvider = {
    try {
      log.debug("Model provider from config [{}]", resolvedConfigPath)
      val providerConfig = config.getConfig(resolvedConfigPath)
      providerConfig.getString("provider") match {
        case "anthropic"       => ModelProvider.Anthropic.fromConfig(providerConfig)
        case "googleai-gemini" => ModelProvider.GoogleAIGemini.fromConfig(providerConfig)
        case "hugging-face"    => ModelProvider.HuggingFace.fromConfig(providerConfig)
        case "ollama"          => ModelProvider.Ollama.fromConfig(providerConfig)
        case "openai"          => ModelProvider.OpenAi.fromConfig(providerConfig)
        case "azure-openai"    => ModelProvider.AzureOpenAi.fromConfig(providerConfig)
        case "local-ai"        => ModelProvider.LocalAI.fromConfig(providerConfig)
        case "bedrock"         => ModelProvider.Bedrock.fromConfig(providerConfig)
        case "vertex-ai"       => ModelProvider.VertexAi.fromConfig(providerConfig)
        case "mistral-ai"      => ModelProvider.MistralAi.fromConfig(providerConfig)
        case fqcn if isFqcn(fqcn) =>
          instantiateCustomProvider(fqcn, providerConfig, resolvedConfigPath)
        case other =>
          throw new IllegalArgumentException(
            s"Unknown model provider [$other] in config [$resolvedConfigPath]. If you are trying to load a custom class implementation, make sure you are using the right full-qualified class name.")
      }
    } catch logInvalidModelProviderConfig(resolvedConfigPath, componentId)
  }

  /** Logs a configuration error in the provider section at `resolvedConfigPath` and rethrows it. */
  private def logInvalidModelProviderConfig(
      resolvedConfigPath: String,
      componentId: String): PartialFunction[Throwable, Nothing] = { case exc: ConfigException =>
    log.error("Invalid model provider configuration at [{}] for agent [{}].", resolvedConfigPath, componentId, exc)
    throw exc
  }

  private def isFqcn(fqcn: String): Boolean = {
    try {
      Class.forName(fqcn)
      true
    } catch {
      case _: ClassNotFoundException => false
    }
  }

  private def instantiateCustomProvider(fqcn: String, providerConfig: Config, resolvedConfigPath: String)(implicit
      system: ActorSystem[_]): ModelProvider.Custom = {
    system.dynamicAccess
      .createInstanceFor[ModelProvider.Custom](fqcn, (classOf[Config] -> providerConfig) :: Nil)
      .recoverWith { case _: ClassNotFoundException | _: NoSuchMethodException =>
        system.dynamicAccess.createInstanceFor[ModelProvider.Custom](fqcn, Nil)
      }
      .recoverWith { case _: ClassNotFoundException | _: NoSuchMethodException =>
        Failure(new IllegalArgumentException(
          s"Custom model provider class [$fqcn] in config [$resolvedConfigPath] must implement ModelProvider.Custom " +
          s"and optionally have a constructor with com.typesafe.config.Config parameter"))
      }
      .get
  }

  /**
   * The extra model request headers a provider already carries. A `Custom` provider builds its own chat model and
   * carries none.
   */
  private def additionalModelRequestHeaders(modelProvider: ModelProvider): Seq[JavaHttpHeader] = {
    val headers = modelProvider match {
      case p: ModelProvider.Anthropic      => p.additionalModelRequestHeaders()
      case p: ModelProvider.GoogleAIGemini => p.additionalModelRequestHeaders()
      case p: ModelProvider.HuggingFace    => p.additionalModelRequestHeaders()
      case p: ModelProvider.LocalAI        => p.additionalModelRequestHeaders()
      case p: ModelProvider.Ollama         => p.additionalModelRequestHeaders()
      case p: ModelProvider.OpenAi         => p.additionalModelRequestHeaders()
      case p: ModelProvider.AzureOpenAi    => p.additionalModelRequestHeaders()
      case p: ModelProvider.VertexAi       => p.additionalModelRequestHeaders()
      case p: ModelProvider.Bedrock        => p.additionalModelRequestHeaders()
      case p: ModelProvider.MistralAi      => p.additionalModelRequestHeaders()
      case p: ModelProvider.FromConfig     => p.additionalModelRequestHeaders()
      case _: ModelProvider.Custom         => java.util.List.of[JavaHttpHeader]()
    }
    headers.asScala.toSeq
  }

  /**
   * Adds the headers stated in code to the ones the configured provider carries. A name stated in both keeps only the
   * value from code, because the runtime appends these headers to the request without removing duplicates. HTTP header
   * names are case-insensitive, so compare them that way.
   */
  private[impl] def mergeAdditionalModelRequestHeaders(
      configured: Seq[JavaHttpHeader],
      statedInCode: Seq[JavaHttpHeader]): Seq[JavaHttpHeader] =
    if (statedInCode.isEmpty) configured
    else {
      val statedNames = statedInCode.map(_.lowercaseName()).toSet
      configured.filterNot(h => statedNames(h.lowercaseName())) ++ statedInCode
    }

  /** The global identity headers switch. */
  private def globalIdentityHeaders(config: Config): Boolean =
    config.getBoolean("akka.javasdk.agent.identity-headers")

  private[impl] def toSpiModelProvider(modelProvider: ModelProvider, config: Config, componentId: String)(implicit
      system: ActorSystem[_]): SpiAgent.ModelProvider =
    toSpiModelProviderWithIdentityHeaders(modelProvider, config, componentId, globalIdentityHeaders(config))

  @tailrec
  private def toSpiModelProviderWithIdentityHeaders(
      modelProvider: ModelProvider,
      config: Config,
      componentId: String,
      identityHeaders: Boolean)(implicit system: ActorSystem[_]): SpiAgent.ModelProvider = {
    modelProvider match {
      case p: ModelProvider.FromConfig =>
        val resolvedConfigPath = resolveModelProviderConfigPath(config, p.configPath())
        val resolved = modelProviderFromResolvedConfig(config, resolvedConfigPath, componentId)
        val statedInCode = p.additionalModelRequestHeaders().asScala.toSeq
        val withHeaders =
          if (statedInCode.isEmpty) resolved
          else
            resolved.withAdditionalModelRequestHeaders(
              mergeAdditionalModelRequestHeaders(additionalModelRequestHeaders(resolved), statedInCode).asJava)
        // the section the provider resolved to may override the global switch
        val sectionIdentityHeaders =
          try {
            val sectionConfig = config.getConfig(resolvedConfigPath)
            if (sectionConfig.hasPath("identity-headers")) sectionConfig.getBoolean("identity-headers")
            else identityHeaders
          } catch logInvalidModelProviderConfig(resolvedConfigPath, componentId)
        toSpiModelProviderWithIdentityHeaders(withHeaders, config, componentId, sectionIdentityHeaders)
      case p: ModelProvider.Anthropic =>
        new SpiAgent.ModelProvider.Anthropic(
          apiKey = p.apiKey,
          modelName = p.modelName,
          baseUrl = p.baseUrl,
          temperature = p.temperature,
          topP = p.topP,
          topK = p.topK,
          maxTokens = p.maxTokens,
          new SpiAgent.ModelSettings(
            p.connectionTimeout().toScala,
            p.responseTimeout().toScala,
            p.maxRetries(),
            p.additionalModelRequestHeaders().asScala.map(_.asInstanceOf[HttpHeader]).toSeq,
            identityHeaders),
          thinkingBudgetTokens = p.thinkingBudgetTokens,
          cacheSystemMessages = p.cacheSystemMessages,
          cacheTools = p.cacheTools,
          adaptiveThinking = p.adaptiveThinking,
          effort = p.effort)
      case p: ModelProvider.GoogleAIGemini =>
        new SpiAgent.ModelProvider.GoogleAIGemini(
          p.apiKey(),
          p.modelName(),
          p.baseUrl(),
          p.temperature(),
          p.topP(),
          p.maxOutputTokens(),
          new SpiAgent.ModelSettings(
            p.connectionTimeout().toScala,
            p.responseTimeout().toScala,
            p.maxRetries(),
            p.additionalModelRequestHeaders().asScala.map(_.asInstanceOf[HttpHeader]).toSeq,
            identityHeaders),
          p.thinkingBudget.toScala.map(_.intValue()),
          p.thinkingLevel,
          p.mediaResolution(),
          p.mediaResolutionPerPartEnabled())
      case p: ModelProvider.HuggingFace =>
        new SpiAgent.ModelProvider.HuggingFace(
          p.accessToken(),
          p.modelId(),
          p.baseUrl(),
          p.temperature(),
          p.topP(),
          p.maxNewTokens(),
          new SpiAgent.ModelSettings(
            p.connectionTimeout().toScala,
            p.responseTimeout().toScala,
            p.maxRetries(),
            p.additionalModelRequestHeaders().asScala.map(_.asInstanceOf[HttpHeader]).toSeq,
            identityHeaders),
          p.thinking())
      case p: ModelProvider.LocalAI =>
        new SpiAgent.ModelProvider.LocalAI(p.baseUrl(), p.modelName(), p.temperature(), p.topP(), p.maxTokens())
      case p: ModelProvider.Ollama =>
        new SpiAgent.ModelProvider.Ollama(
          p.baseUrl(),
          p.modelName(),
          p.temperature(),
          p.topP(),
          new SpiAgent.ModelSettings(
            p.connectionTimeout().toScala,
            p.responseTimeout().toScala,
            p.maxRetries(),
            p.additionalModelRequestHeaders().asScala.map(_.asInstanceOf[HttpHeader]).toSeq,
            identityHeaders),
          p.think)
      case p: ModelProvider.OpenAi =>
        new SpiAgent.ModelProvider.OpenAi(
          apiKey = p.apiKey,
          modelName = p.modelName,
          baseUrl = p.baseUrl,
          temperature = p.temperature,
          topP = p.topP,
          maxTokens = p.maxTokens,
          maxCompletionTokens = p.maxCompletionTokens,
          new SpiAgent.ModelSettings(
            p.connectionTimeout().toScala,
            p.responseTimeout().toScala,
            p.maxRetries(),
            p.additionalModelRequestHeaders().asScala.map(_.asInstanceOf[HttpHeader]).toSeq,
            identityHeaders),
          thinking = p.thinking,
          api = p.api match {
            case ModelProvider.OpenAiApi.CHAT_COMPLETIONS => SpiAgent.ModelProvider.OpenAiApi.ChatCompletions
            case ModelProvider.OpenAiApi.RESPONSES        => SpiAgent.ModelProvider.OpenAiApi.Responses
          },
          reasoningEffort = p.reasoningEffort)
      case p: ModelProvider.AzureOpenAi =>
        new SpiAgent.ModelProvider.AzureOpenAi(
          endpoint = p.endpoint,
          deploymentName = p.deploymentName,
          apiKey = p.apiKey,
          temperature = p.temperature,
          topP = p.topP,
          maxTokens = p.maxTokens,
          maxCompletionTokens = p.maxCompletionTokens,
          frequencyPenalty = p.frequencyPenalty,
          presencePenalty = p.presencePenalty,
          seed = p.seed,
          stop = p.stop.asScala.toList,
          reasoningEffort = p.reasoningEffort,
          serviceVersion = p.serviceVersion,
          new SpiAgent.ModelSettings(
            p.connectionTimeout().toScala,
            p.responseTimeout().toScala,
            p.maxRetries(),
            p.additionalModelRequestHeaders().asScala.map(_.asInstanceOf[HttpHeader]).toSeq,
            identityHeaders))
      case p: ModelProvider.VertexAi =>
        new SpiAgent.ModelProvider.VertexAi(
          modelName = p.modelName,
          projectId = p.projectId,
          location = p.location,
          apiKey = p.apiKey,
          baseUrl = p.baseUrl,
          apiVersion = p.apiVersion,
          modelSettings = new SpiAgent.ModelSettings(
            p.connectionTimeout().toScala,
            p.responseTimeout().toScala,
            p.maxRetries(),
            p.additionalModelRequestHeaders().asScala.map(_.asInstanceOf[HttpHeader]).toSeq,
            identityHeaders),
          temperature = p.temperature,
          topP = p.topP,
          thinkingBudget = p.thinkingBudget,
          maxOutputTokens = p.maxOutputTokens,
          thinkingLevel = p.thinkingLevel)
      case p: ModelProvider.Custom =>
        new SpiAgent.ModelProvider.Custom(
          providerName = p.getClass.getName,
          modelName = p.modelName(),
          createChatModel = () => p.createChatModel(),
          createStreamingChatModel = () => p.createStreamingChatModel())
      case p: ModelProvider.Bedrock =>
        new SpiAgent.ModelProvider.Bedrock(
          region = p.region,
          modelId = p.modelId,
          maxOutputTokens = p.maxOutputTokens,
          reasoningTokenBudget = p.reasoningTokenBudget,
          additionalModelRequestFields = p.additionalModelRequestFields.asScala.toMap,
          accessToken = p.accessToken,
          temperature = p.temperature,
          topP = p.topP,
          maxTokens = p.maxTokens,
          modelSettings = new SpiAgent.ModelSettings(
            FiniteDuration.apply(30, TimeUnit.SECONDS),
            p.responseTimeout().toScala,
            p.maxRetries(),
            p.additionalModelRequestHeaders().asScala.map(_.asInstanceOf[HttpHeader]).toSeq,
            identityHeaders),
          promptCaching = p.promptCaching.toScala.map {
            case ModelProvider.BedrockPromptCachePlacement.AFTER_SYSTEM =>
              SpiAgent.ModelProvider.BedrockPromptCachePlacement.AfterSystem
            case ModelProvider.BedrockPromptCachePlacement.AFTER_USER_MESSAGE =>
              SpiAgent.ModelProvider.BedrockPromptCachePlacement.AfterUserMessage
            case ModelProvider.BedrockPromptCachePlacement.AFTER_TOOLS =>
              SpiAgent.ModelProvider.BedrockPromptCachePlacement.AfterTools
            case ModelProvider.BedrockPromptCachePlacement.AFTER_LAST_USER_MESSAGE =>
              SpiAgent.ModelProvider.BedrockPromptCachePlacement.AfterLastUserMessage
          })
      case p: ModelProvider.MistralAi =>
        new SpiAgent.ModelProvider.MistralAi(
          apiKey = p.apiKey,
          modelName = p.modelName,
          baseUrl = p.baseUrl,
          temperature = p.temperature,
          topP = p.topP,
          maxTokens = p.maxTokens,
          safePrompt = p.safePrompt,
          randomSeed = p.randomSeed,
          frequencyPenalty = p.frequencyPenalty,
          presencePenalty = p.presencePenalty,
          stopSequences = p.stopSequences.asScala.toList,
          thinking = p.thinking,
          modelSettings = new SpiAgent.ModelSettings(
            p.connectionTimeout().toScala,
            p.responseTimeout().toScala,
            p.maxRetries(),
            p.additionalModelRequestHeaders().asScala.map(_.asInstanceOf[HttpHeader]).toSeq,
            identityHeaders))
    }
  }

  @nowarn("msg=deprecated")
  private[impl] def toSpiMcpEndpoints(
      remoteMcpTools: Seq[RemoteMcpTools],
      guardrails: AgentGuardrails,
      mcpServerUrl: String => String = identity): Seq[SpiAgent.McpToolEndpointDescriptor] =
    remoteMcpTools.map {
      case remoteMcp: RemoteMcpToolsImpl =>
        val additionalClientHeaders = remoteMcp.additionalClientHeaders.map(_.asInstanceOf[HttpHeader])
        val toolNameFilter: String => Boolean = remoteMcp.toolNameFilter match {
          case Some(predicate) => predicate.test
          case None            => (_: String) => true
        }
        val toolInterceptor = remoteMcp.interceptor.map(new McpToolCallHooksAdapter(_))
        val toolTimeout =
          if (remoteMcp.timeout == Duration.Zero) None
          else Some(remoteMcp.timeout)
        remoteMcp.address match {
          case RemoteMcpToolsImpl.Url(url) =>
            new SpiAgent.McpToolEndpointDescriptor(
              mcpEndpoint = mcpServerUrl(url),
              additionalClientHeaders = additionalClientHeaders,
              toolNameFilter = toolNameFilter,
              toolInterceptor = toolInterceptor,
              toolTimeout = toolTimeout,
              requestGuardrails = guardrails.legacyMcpToolRequestGuardrails,
              responseGuardrails = guardrails.legacyMcpToolResponseGuardrails,
              toolCallGuardrails = guardrails.toolCallGuardrails)
          case RemoteMcpToolsImpl.Named(name) =>
            // The SPI has the deprecated text guardrails only for a URL, so they would not run for this server.
            if (guardrails.legacyMcpToolRequestGuardrails.nonEmpty || guardrails.legacyMcpToolResponseGuardrails.nonEmpty)
              throw new IllegalArgumentException(
                s"The remote MCP server [$name] of the configuration does not support a TextGuardrail " +
                "for MCP tools. Use a ToolCallGuardrail.")
            new SpiAgent.McpToolEndpointDescriptor(
              address = new SpiAgent.McpServerAddress.Named(name),
              additionalClientHeaders = additionalClientHeaders,
              toolNameFilter = toolNameFilter,
              toolInterceptor = toolInterceptor,
              toolTimeout = toolTimeout,
              toolCallGuardrails = guardrails.toolCallGuardrails)
        }
      case other => throw new IllegalArgumentException(s"Unsupported remote mcp tools impl $other")
    }

  private[impl] def validateA2aAgentNames(remoteA2aAgents: Seq[RemoteA2aAgent]): Unit =
    remoteA2aAgents
      .collect { case a: RemoteA2aAgentImpl => a.name }
      .groupBy(identity)
      .collectFirst { case (name, names) if names.size > 1 => name }
      .foreach(name => throw new IllegalArgumentException(s"The remote A2A agent [$name] is added more than once"))

  /** Fails when a remote A2A agent is added twice or has no card URL in the configuration of the service. */
  private[impl] def validateA2aAgentsConfigured(
      remoteA2aAgents: Seq[RemoteA2aAgent],
      applicationConfig: Config,
      componentId: String): Unit = {
    validateA2aAgentNames(remoteA2aAgents)
    remoteA2aAgents.foreach {
      case remoteA2a: RemoteA2aAgentImpl =>
        val path = ConfigUtil.joinPath("akka", "javasdk", "agent", "a2a-client", "agents", remoteA2a.name, "card-url")
        if (!applicationConfig.hasPath(path))
          throw new IllegalArgumentException(
            s"Agent [$componentId] uses the remote A2A agent [${remoteA2a.name}], which has no card-url configured. " +
            s"Set [$path] in the configuration of the service.")
      case _ => ()
    }
  }

  /** Fails when a remote MCP server of the configuration has no URL in the configuration of the service. */
  private[impl] def validateMcpServersConfigured(
      remoteMcpTools: Seq[RemoteMcpTools],
      applicationConfig: Config,
      componentId: String): Unit =
    remoteMcpTools.foreach {
      case RemoteMcpToolsImpl(RemoteMcpToolsImpl.Named(name), _, _, _, _) =>
        val path = ConfigUtil.joinPath("akka", "javasdk", "agent", "mcp-client", "servers", name, "url")
        if (!applicationConfig.hasPath(path))
          throw new IllegalArgumentException(
            s"Agent [$componentId] uses the remote MCP server [$name], which has no url configured. " +
            s"Set [$path] in the configuration of the service.")
      case _ => ()
    }

  /**
   * The runtime has no model request with both the legacy model guardrails and remote A2A agents.
   *
   * @param legacyGuardrailLabels
   *   the TextGuardrail entries for the model request or the model response that are bound to the agent
   */
  private[impl] def rejectLegacyGuardrailsWithA2aAgents(
      componentId: String,
      a2aAgentDescriptors: Seq[SpiAgent.A2aAgentDescriptor],
      legacyGuardrailLabels: Seq[String]): Unit =
    if (a2aAgentDescriptors.nonEmpty)
      throw new IllegalArgumentException(
        s"Agent [$componentId] uses a remote A2A agent and a deprecated TextGuardrail for the model request or the " +
        s"model response: ${legacyGuardrailLabels.mkString(", ")}. " +
        "Use a ModelCallGuardrail and an AgentResponseGuardrail instead of the TextGuardrail, " +
        "or remove the agent from each of these guardrails.")

  private[impl] def toSpiA2aAgents(
      remoteA2aAgents: Seq[RemoteA2aAgent],
      guardrails: AgentGuardrails): Seq[SpiAgent.A2aAgentDescriptor] = {
    validateA2aAgentNames(remoteA2aAgents)
    remoteA2aAgents.map {
      case remoteA2a: RemoteA2aAgentImpl =>
        new SpiAgent.A2aAgentDescriptor(
          name = remoteA2a.name,
          skillFilter = remoteA2a.skillFilter match {
            case Some(predicate) => predicate.test
            case None            => (_: String) => true
          },
          // the tool-call guardrails of a skill are looked up by its skill id
          toolCallGuardrails = guardrails.toolCallGuardrails,
          toolTimeout =
            if (remoteA2a.timeout == Duration.Zero) None
            else Some(remoteA2a.timeout))
      case other => throw new IllegalArgumentException(s"Unsupported remote A2A agent impl $other")
    }
  }

  // The runtime calls the hooks with the tool name on the MCP server.
  private final class McpToolCallHooksAdapter(javaInterceptor: RemoteMcpTools.ToolInterceptor)
      extends SpiAgent.McpToolCallHooks {

    override def interceptRequest(toolCallRequest: SpiAgent.ToolCallRequest): Future[String] =
      Future.fromTry(Try {
        val context = new McpToolInterceptorContext(toolCallRequest.name, isError = false)
        javaInterceptor.interceptRequest(context, toolCallRequest.arguments)
      })

    override def interceptResponse(
        toolCallRequest: SpiAgent.ToolCallRequest,
        arguments: String,
        result: SpiAgent.McpToolCallResult): Future[SpiAgent.McpToolCallResult] =
      Future.fromTry(Try {
        val text = javaInterceptor.interceptResponse(
          new McpToolInterceptorContext(toolCallRequest.name, result.isError),
          arguments,
          result.text)
        new SpiAgent.McpToolCallResult(text, result.isError)
      })
  }

  private final class McpToolInterceptorContext(override val toolName: String, override val isError: Boolean)
      extends RemoteMcpTools.ToolInterceptorContext

  private[agent] def toSpiDetailLevel(
      level: ImageMessageContent.DetailLevel): SpiAgent.ImageMessageContent.DetailLevel =
    level match {
      case ImageMessageContent.DetailLevel.LOW        => SpiAgent.ImageMessageContent.Low
      case ImageMessageContent.DetailLevel.MEDIUM     => SpiAgent.ImageMessageContent.Medium
      case ImageMessageContent.DetailLevel.HIGH       => SpiAgent.ImageMessageContent.High
      case ImageMessageContent.DetailLevel.ULTRA_HIGH => SpiAgent.ImageMessageContent.UltraHigh
      case ImageMessageContent.DetailLevel.AUTO       => SpiAgent.ImageMessageContent.Auto
    }

  private[agent] def fromSpiDetailLevel(
      level: SpiAgent.ImageMessageContent.DetailLevel): ImageMessageContent.DetailLevel =
    knownOr(ImageMessageContent.DetailLevel.AUTO) {
      level match {
        case SpiAgent.ImageMessageContent.Low       => ImageMessageContent.DetailLevel.LOW
        case SpiAgent.ImageMessageContent.Medium    => ImageMessageContent.DetailLevel.MEDIUM
        case SpiAgent.ImageMessageContent.High      => ImageMessageContent.DetailLevel.HIGH
        case SpiAgent.ImageMessageContent.UltraHigh => ImageMessageContent.DetailLevel.ULTRA_HIGH
        case SpiAgent.ImageMessageContent.Auto      => ImageMessageContent.DetailLevel.AUTO
      }
    }

  private[impl] def toSpiMessageContent(messageContent: MessageContent): SpiAgent.MessageContent =
    messageContent match {
      case content: MessageContent.TextMessageContent =>
        new SpiAgent.TextMessageContent(content.text())

      case content: MessageContent.ImageUrlMessageContent =>
        new SpiAgent.ImageUriMessageContent(
          content.uri,
          toSpiDetailLevel(content.detailLevel()),
          content.mimeType().toScala)

      case content: MessageContent.PdfUrlMessageContent =>
        new SpiAgent.PdfUriMessageContent(content.uri)

      case _: MessageContent.ImageDataMessageContent =>
        throw new UnsupportedOperationException(
          "Inline image data message content cannot be sent as input. Upload to object storage and " +
          "reference it via an object:// URI, or use a URI-referenced content type.")

      case _: MessageContent.PdfDataMessageContent =>
        throw new UnsupportedOperationException(
          "Inline PDF data message content cannot be sent as input. Upload to object storage and " +
          "reference it via an object:// URI, or use a URI-referenced content type.")
    }

  /**
   * Converts a [[MessageContent]] returned by a tool into its SPI form. Unlike [[toSpiMessageContent]] (used for user
   * input, which rejects inline bytes), a tool result may carry inline image/PDF bytes; those become the corresponding
   * SPI bytes variants so the runtime can feed them to the model without an object-storage round-trip. Text and
   * URI-referenced content reuse the input mapping.
   */
  private[agent] def toSpiToolResultContent(messageContent: MessageContent): SpiAgent.MessageContent =
    messageContent match {

      case img: MessageContent.ImageDataMessageContent =>
        val mimeType = img
          .mimeType()
          .toScala
          .getOrElse(throw new IllegalArgumentException("Inline image tool result requires a mimeType"))

        new SpiAgent.ImageBytesMessageContent(
          ByteString.fromArrayUnsafe(img.data()),
          mimeType,
          toSpiDetailLevel(img.detailLevel()))

      case pdf: MessageContent.PdfDataMessageContent =>
        new SpiAgent.PdfBytesMessageContent(ByteString.fromArrayUnsafe(pdf.data()))

      case other =>
        // Text and URI-referenced content: same mapping as user input.
        toSpiMessageContent(other)
    }

  private[agent] def fromSpiMessageContent(mc: SpiAgent.MessageContent): MessageContent = mc match {

    case t: SpiAgent.TextMessageContent =>
      MessageContent.TextMessageContent.from(t.text)

    case img: SpiAgent.ImageUriMessageContent =>
      val detail = fromSpiDetailLevel(img.detailLevel)
      img.mimeType match {
        case Some(mime) =>
          new ImageUrlMessageContent(img.uri, detail, java.util.Optional.of(mime))
        case None =>
          new ImageUrlMessageContent(img.uri, detail)
      }

    case pdf: SpiAgent.PdfUriMessageContent =>
      new PdfUrlMessageContent(pdf.uri)

    case img: SpiAgent.ImageBytesMessageContent =>
      new MessageContent.ImageBytesMessageContent(
        img.bytes.toArrayUnsafe(),
        Option(img.mimeType).filter(_.nonEmpty).toJava,
        fromSpiDetailLevel(img.detailLevel))

    case pdf: SpiAgent.PdfBytesMessageContent =>
      new MessageContent.PdfBytesMessageContent(pdf.bytes.toArrayUnsafe())
  }

  /** SPI message content → session-memory content; inline bytes degrade to a placeholder. */
  private[agent] def toSessionMemoryContent(mc: SpiAgent.MessageContent): SessionMessage.MessageContent =
    mc match {
      case t: SpiAgent.TextMessageContent =>
        new SessionMessage.MessageContent.TextMessageContent(t.text)
      case img: SpiAgent.ImageUriMessageContent =>
        new SessionMessage.MessageContent.ImageUriMessageContent(
          img.uri.toString,
          fromSpiDetailLevel(img.detailLevel),
          img.mimeType.toJava)
      case pdf: SpiAgent.PdfUriMessageContent =>
        new SessionMessage.MessageContent.PdfUriMessageContent(pdf.uri.toString)
      case _: SpiAgent.ImageBytesMessageContent =>
        new SessionMessage.MessageContent.TextMessageContent(SessionMessage.MessageContent.IMAGE_PLACEHOLDER)
      case _: SpiAgent.PdfBytesMessageContent =>
        new SessionMessage.MessageContent.TextMessageContent(SessionMessage.MessageContent.PDF_PLACEHOLDER)
    }

  /** Session-memory content → SPI message content. */
  private[agent] def toSpiSessionContent(content: SessionMessage.MessageContent): SpiAgent.MessageContent =
    content match {
      case c: SessionMessage.MessageContent.TextMessageContent =>
        new SpiAgent.TextMessageContent(c.text())
      case c: SessionMessage.MessageContent.ImageUriMessageContent =>
        new SpiAgent.ImageUriMessageContent(
          URI.create(c.uri()),
          toSpiDetailLevel(c.detailLevel()),
          c.mimeType().toScala)
      case c: SessionMessage.MessageContent.PdfUriMessageContent =>
        new SpiAgent.PdfUriMessageContent(URI.create(c.uri()))
    }

  private[agent] def toSessionTokenUsage(usage: SpiAgent.SpiTokenUsage): TokenUsage =
    new TokenUsage(
      usage.inputTokenCount,
      usage.outputTokenCount,
      usage.cacheReadInputTokenCount,
      usage.cacheWriteInputTokenCount,
      usage.effectiveInputTokenCount)

  /**
   * A single text content yields a [[SessionMessage.ToolCallResponse]]; otherwise a
   * [[SessionMessage.MultimodalToolCallResponse]].
   */
  private[agent] def toSessionToolCallResponse(
      timestamp: Instant,
      componentId: String,
      id: String,
      name: String,
      spiContents: Seq[SpiAgent.MessageContent],
      sanitized: Boolean,
      isError: Boolean): SessionMessage = {
    val contents = spiContents.map(toSessionMemoryContent)
    contents match {
      case Seq(t: SessionMessage.MessageContent.TextMessageContent) =>
        new SessionMessage.ToolCallResponse(timestamp, componentId, id, name, t.text(), sanitized, isError)
      case _ =>
        new SessionMessage.MultimodalToolCallResponse(
          timestamp,
          componentId,
          id,
          name,
          contents.asJava,
          sanitized,
          isError)
    }
  }

  private[agent] def toSpiContentLoader(
      javaContentLoader: ContentLoader,
      ec: ExecutionContext): SpiAgent.SpiContentLoader =
    new SpiAgent.SpiContentLoader {
      override def implementationClassName: String = javaContentLoader.getClass.getName

      override def load(messageContent: LoadableMessageContent): Future[SpiAgent.SpiLoadedContent] =
        Future {
          val loaded = javaContentLoader.load(fromSpiLoadable(messageContent))
          new SpiAgent.SpiLoadedContent(loaded.data(), loaded.mimeType().toScala)
        }(ec)

      private def fromSpiLoadable(messageContent: LoadableMessageContent): MessageContent.LoadableMessageContent =
        messageContent match {
          case content: SpiAgent.ImageUriMessageContent =>
            val detailLevel = fromSpiDetailLevel(content.detailLevel)
            val mimeType =
              content.mimeType.map(java.util.Optional.of[String]).getOrElse(java.util.Optional.empty[String]())
            new MessageContent.ImageUrlMessageContent(content.uri, detailLevel, mimeType)
          case content: SpiAgent.PdfUriMessageContent =>
            new PdfUrlMessageContent(content.uri)
        }
    }

  private[agent] def toSpiContextMessages(sessionHistory: SessionHistory): Vector[SpiAgent.ContextMessage] =
    sessionHistory
      .messages()
      .asScala
      .map {
        case m: AiMessage =>
          val toolRequests = m
            .toolCallRequests()
            .asScala
            .map { req =>
              new SpiAgent.ToolCallRequest(req.id(), req.name(), req.arguments())
            }
            .toSeq
          new SpiAgent.ContextMessage.AiMessage(
            m.text(),
            toolRequests,
            m.thinking().toScala,
            m.attributes().asScala.toMap)
        case m: UserMessage =>
          new SpiAgent.ContextMessage.UserMessage(Seq(new SpiAgent.TextMessageContent(m.text())), m.sanitized())
        case m: MultimodalUserMessage =>
          val contents = m.contents().asScala.map(toSpiSessionContent).toSeq
          new SpiAgent.ContextMessage.UserMessage(contents, m.sanitized())
        case m: ToolCallResponse =>
          new ContextMessage.ToolCallResponseMessage(
            m.id(),
            m.name(),
            Seq(new SpiAgent.TextMessageContent(m.text())),
            m.sanitized(),
            m.isError())
        case m: SessionMessage.MultimodalToolCallResponse =>
          val contents = m.contents().asScala.map(toSpiSessionContent).toSeq
          new ContextMessage.ToolCallResponseMessage(m.id(), m.name(), contents, m.sanitized(), m.isError())
        case m =>
          throw new IllegalStateException("Unsupported message type " + m.getClass.getName)
      }
      .toVector

}

/**
 * INTERNAL API
 */
@InternalApi
private[impl] final class AgentImpl(
    componentId: String,
    sessionId: String,
    val factory: AgentContext => AnyRef,
    sdkExecutionContext: ExecutionContext,
    tracerFactory: () => Tracer,
    serializer: Serializer,
    componentDescriptor: ComponentDescriptor,
    regionInfo: RegionInfo,
    promptTemplateClient: Option[OtelContext] => PromptTemplateClient,
    componentClient: Option[OtelContext] => ComponentClient,
    overrideModelProvider: OverrideModelProvider,
    dependencyProvider: Option[DependencyProvider],
    guardrails: AgentGuardrails,
    config: Config,
    eventLogClient: EventLogClient,
    agentRegistry: AgentRegistry,
    mcpServerUrl: String => String,
    _system: ActorSystem[_])
    extends SpiAgent {
  import AgentImpl._

  implicit val system: ActorSystem[_] = _system
  private val materializer: Materializer = SystemMaterializer(system).materializer

  // Router only for request-based agents (not autonomous)
  private lazy val router: ReflectiveAgentRouter[Agent] = {
    new ReflectiveAgentRouter[Agent](
      factory.asInstanceOf[AgentContext => Agent],
      componentDescriptor.methodInvokers,
      serializer)
  }

  @nowarn("msg=deprecated")
  override def handleCommand(command: SpiAgent.Command): Future[SpiAgent.Effect] =
    Future {

      val telemetryContext = Option(command.telemetryContext)

      // smuggling 0 arity methods called from the component client through here
      val cmdPayload = command.payload.getOrElse(BytesPayload.empty)
      val metadata: Metadata = MetadataImpl.of(command.metadata)
      val agentContext =
        new AgentContextImpl(sessionId, regionInfo, metadata, telemetryContext, tracerFactory)

      val traceScope = Telemetry.makeCurrent(telemetryContext)
      try {
        // we need the agent at this scope.
        // therefore, we initialize it exceptionally outside the router
        val agent = factory(agentContext).asInstanceOf[Agent]
        val commandEffect = router.handleCommand(agent, command.name, cmdPayload, agentContext)

        def primaryEffect =
          commandEffect match {
            case e: AgentEffectImpl       => e.primaryEffect
            case e: AgentStreamEffectImpl => e.primaryEffect
          }

        def secondaryEffect =
          commandEffect match {
            case e: AgentEffectImpl       => e.secondaryEffect
            case e: AgentStreamEffectImpl => e.secondaryEffect
          }

        def errorOrReply: Either[SpiAgent.Error, (BytesPayload, SpiMetadata)] = {
          secondaryEffect match {
            case ErrorReplyImpl(commandException) =>
              Left(new SpiAgent.Error(commandException.getMessage, Some(serializer.toBytes(commandException))))
            case MessageReplyImpl(message, m) =>
              val replyPayload = serializer.toBytesAsJson(message)
              val metadata = MetadataImpl.toSpi(m)
              Right(replyPayload -> metadata)
            case NoSecondaryEffectImpl =>
              throw new IllegalStateException("Expected reply or error")
          }
        }

        primaryEffect match {
          case req: RequestModel =>
            val systemMessage = req.systemMessage match {
              case ConstantSystemMessage(message) => message
              case TemplateSystemMessage(templateId, args) =>
                val template = promptTemplateClient(telemetryContext).getPromptTemplate(templateId)
                // Without arguments, the agent sends the template as written, so a % in it needs no escape.
                if (args.isEmpty) template
                else template.formatted(args: _*)
            }
            val modelProvider = overrideModelProvider.getModelProviderForAgent(componentId).getOrElse(req.modelProvider)
            val spiModelProvider = toSpiModelProvider(modelProvider)
            val metadata = MetadataImpl.toSpi(req.replyMetadata)
            val sessionMemoryClient = deriveSessionMemoryClient(req.memoryProvider, telemetryContext)
            val additionalContext = toSpiContextMessages(sessionMemoryClient.getHistory(sessionId))
            val mcpToolEndpoints = toSpiMcpEndpoints(req.mcpTools)
            AgentImpl.validateA2aAgentsConfigured(req.a2aAgents, config, componentId)
            val a2aAgentDescriptors = AgentImpl.toSpiA2aAgents(req.a2aAgents, guardrails)

            val allToolClasses =
              agent.getClass +: req.toolInstancesOrClasses.map {
                case cls: Class[_] => cls
                case any           => any.getClass
              }

            // first, we need to validate them all against tool name clashes
            // unlikely, but better to crash it them have them shadowing each other
            FunctionTools.validateNames(allToolClasses)

            val toolDescriptors =
              guardrails.withToolGuardrails(allToolClasses.flatMap(FunctionTools.descriptorsFor))

            val functionTools =
              FunctionTools.toolInvokersFor(agent) ++
              req.toolInstancesOrClasses.flatMap {
                case cls: Class[_] if Reflect.isToolCandidate(cls) =>
                  FunctionTools.toolComponentInvokersFor(cls, componentClient(telemetryContext))
                case cls: Class[_] => FunctionTools.toolInvokersFor(cls, dependencyProvider)
                case any           => FunctionTools.toolInvokersFor(any)
              }.toMap

            val toolExecutor = new ToolExecutor(functionTools, serializer)

            val responseSchema =
              if (req.includeJsonSchema)
                Some(JsonSchema.jsonSchemaFor(req.responseType))
              else
                None

            val userMessageAt = Instant.now()

            val agentRole = Reflect.readAgentRole(agent.getClass)
            val spiContentLoader = req.contentLoader.map(toSpiContentLoader)
            val spiUserMessage = toSpiUserMessage(req.userMessage)
            val failureMapping = req.failureMapping.map(mapSpiAgentException)
            val onSuccessAsSent = (sentUserMessage: SpiAgent.UserMessage, results: Seq[SpiAgent.Response]) =>
              onSuccess(sessionMemoryClient, sentUserMessage, userMessageAt, agentRole, results)
            val callToolFunction = (request: SpiAgent.ToolCallCommand) =>
              Future {
                Telemetry.withCurrentContext(Option(request.telemetryContext))(toolExecutor.executeMultimodal(request))
              }(sdkExecutionContext)

            if (guardrails.hasLegacyModelGuardrails) {
              AgentImpl.rejectLegacyGuardrailsWithA2aAgents(
                componentId,
                a2aAgentDescriptors,
                guardrails.legacyModelGuardrailLabels)
              new SpiAgent.RequestModelEffect(
                modelProvider = spiModelProvider,
                systemMessage = systemMessage,
                userMessage = spiUserMessage,
                additionalContext = additionalContext,
                toolDescriptors = toolDescriptors,
                mcpClientDescriptors = mcpToolEndpoints,
                responseType = req.responseType,
                responseSchema = responseSchema,
                responseMapping = req.responseMapping,
                failureMapping = failureMapping,
                replyMetadata = metadata,
                onSuccessAsSent = onSuccessAsSent,
                requestGuardrails = guardrails.legacyModelRequestGuardrails,
                responseGuardrails = guardrails.legacyModelResponseGuardrails,
                guardrails = guardrails.guardrails,
                contentLoader = spiContentLoader,
                callToolFunction = callToolFunction)
            } else
              new SpiAgent.RequestModelEffect(
                modelProvider = spiModelProvider,
                systemMessage = systemMessage,
                userMessage = spiUserMessage,
                additionalContext = additionalContext,
                toolDescriptors = toolDescriptors,
                mcpClientDescriptors = mcpToolEndpoints,
                responseType = req.responseType,
                responseSchema = responseSchema,
                responseMapping = req.responseMapping,
                failureMapping = failureMapping,
                replyMetadata = metadata,
                onSuccessAsSent = onSuccessAsSent,
                guardrails = guardrails.guardrails,
                contentLoader = spiContentLoader,
                callToolFunction = callToolFunction,
                a2aAgentDescriptors = a2aAgentDescriptors)

          case NoPrimaryEffect =>
            errorOrReply match {
              case Left(err) =>
                new SpiAgent.ErrorEffect(err)
              case Right((reply, metadata)) =>
                new SpiAgent.ReplyEffect(reply, metadata)
            }
        }

      } catch {
        case e: CommandException =>
          val serializedException = serializer.toBytes(e)
          new SpiAgent.ErrorEffect(error = new SpiAgent.Error(e.getMessage, Some(serializedException)))
        case e: HandlerNotFoundException =>
          throw AgentException(command.name, e.getMessage, Some(e))
        case BadRequestException(msg) =>
          new SpiAgent.ErrorEffect(error = new SpiAgent.Error(msg, None))
        case e: AgentException => throw e
        case NonFatal(error) =>
          throw AgentException(command.name, s"Unexpected failure: $error", Some(error))
      } finally {
        traceScope.close()
      }

    }(sdkExecutionContext)

  private def toSpiUserMessage(userMessage: agent.UserMessage): SpiAgent.UserMessage = {
    val contents = userMessage.contents().asScala.map(asd => toSpiMessageContent(asd))
    new SpiAgent.UserMessage(contents.toSeq)
  }

  private def toSpiMessageContent(messageContent: MessageContent): SpiAgent.MessageContent =
    AgentImpl.toSpiMessageContent(messageContent)

  private def toSpiContentLoader(javaContentLoader: ContentLoader): SpiAgent.SpiContentLoader =
    AgentImpl.toSpiContentLoader(javaContentLoader, sdkExecutionContext)

  private def toSpiMcpEndpoints(remoteMcpTools: Seq[RemoteMcpTools]): Seq[SpiAgent.McpToolEndpointDescriptor] =
    AgentImpl.toSpiMcpEndpoints(remoteMcpTools, guardrails, mcpServerUrl)

  private def deriveSessionMemoryClient(
      memoryProvider: MemoryProvider,
      telemetryContext: Option[OtelContext]): SessionMemory = {
    memoryProvider match {
      case _: MemoryProvider.Disabled =>
        new SessionMemoryClient(
          componentClient(telemetryContext),
          eventLogClient,
          serializer,
          agentRegistry,
          materializer,
          MemorySettings.disabled())

      case p: MemoryProvider.LimitedWindowMemoryProvider =>
        new SessionMemoryClient(
          componentClient(telemetryContext),
          eventLogClient,
          serializer,
          agentRegistry,
          materializer,
          new MemorySettings(p.read(), p.write(), p.readLastN(), p.filters()))

      case p: MemoryProvider.CustomMemoryProvider =>
        // Custom providers own their own filtering/limit/storage semantics; the journal-fallback
        // path that lives in SessionMemoryClient does not apply here.
        p.sessionMemory()

      case p: MemoryProvider.FromConfig =>
        val actualPath =
          if (p.configPath() == "")
            "akka.javasdk.agent.memory"
          else
            p.configPath()
        new SessionMemoryClient(
          componentClient(telemetryContext),
          eventLogClient,
          serializer,
          agentRegistry,
          materializer,
          config.getConfig(actualPath))

      case p: MemoryProvider.InterceptedMemoryProvider =>
        val inner = deriveSessionMemoryClient(p.delegate, telemetryContext)
        new InterceptingSessionMemory(inner, p.interceptor)
    }
  }

  // The runtime hands back the user message and the tool results as it sent them to the model, so onSuccess stores
  // them as sanitized.
  private def onSuccess(
      sessionMemoryClient: SessionMemory,
      sentUserMessage: SpiAgent.UserMessage,
      userMessageAt: Instant,
      agentRole: Option[String],
      responses: Seq[SpiAgent.Response]): Unit = {

    // AiMessages and ToolCallResponses
    val responseMessages: Seq[SessionMessage] =
      responses.map {
        case res: SpiAgent.ModelResponse =>
          val requests = res.toolRequests.map { req =>
            new ToolCallRequest(req.id, req.name, req.arguments)
          }.asJava

          val attributes = res.attributes.asJava
          val keptAttributes = ModelAttributes.keepStringValues(attributes)
          ModelAttributes.logDroppedAttributes(componentId, sessionId, attributes, keptAttributes)

          new AiMessage(
            res.timestamp,
            res.content,
            componentId,
            requests,
            res.thinking.toJava,
            toSessionTokenUsage(res.tokenUsage),
            keptAttributes)

        case res: SpiAgent.ToolCallResponse =>
          AgentImpl.toSessionToolCallResponse(
            res.timestamp,
            componentId,
            res.id,
            res.name,
            res.contents,
            sanitized = true,
            isError = res.isError)
      }

    if (sentUserMessage.textOnly) {
      sessionMemoryClient.addInteraction(
        sessionId,
        new UserMessage(userMessageAt, sentUserMessage.textContent.getOrElse(""), componentId, true),
        responseMessages.asJava)
    } else {
      val contents = sentUserMessage.contents.map(AgentImpl.toSessionMemoryContent).asJava
      sessionMemoryClient.addInteraction(
        sessionId,
        new MultimodalUserMessage(userMessageAt, contents, componentId, true),
        responseMessages.asJava)
    }
  }

  private def mapSpiAgentException(func: Throwable => Any): Throwable => Any =
    (throwable: Throwable) => func(AgentImpl.toSdkException(throwable))

  private def toSpiModelProvider(modelProvider: ModelProvider): SpiAgent.ModelProvider =
    AgentImpl.toSpiModelProvider(modelProvider, config, componentId)

  override def serialize(message: Any): BytesPayload = {
    serializer.toBytesAsJson(message)
  }

  override def deserialize(modelResponse: String, responseType: Class[_]): Any = {
    try {
      if (responseType == classOf[String]) {
        modelResponse
      } else {
        // We might be able to bypass serialization roundtrip here, but might be good to catch invalid json
        // as early as possible.
        // The content type isn't used in this fromBytes.

        serializer.fromBytes(
          responseType,
          new BytesPayload(ByteString.fromString(modelResponse), Serializer.JsonContentTypePrefix + "object"))
      }
    } catch {
      case e: IllegalArgumentException => throw new JsonParsingException(e.getMessage, e, modelResponse)
    }
  }

}
