/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import akka.annotation.InternalApi
import akka.javasdk.a2a.A2aUserMessage
import akka.javasdk.a2a.A2aPart
import akka.javasdk.a2a.A2aAgentMessage
import akka.javasdk.a2a.A2aResponse
import akka.javasdk.a2a.A2aTask
import akka.javasdk.a2a.AbstractA2aEndpoint
import akka.javasdk.annotations.Acl
import akka.javasdk.annotations.JWT
import akka.javasdk.annotations.a2a.A2aEndpoint
import akka.javasdk.impl.AclDescriptorFactory.deriveAclOptions
import akka.javasdk.impl.JwtDescriptorFactory.deriveJWTOptions
import akka.javasdk.impl.telemetry.Telemetry
import akka.runtime.sdk.spi.A2aEndpointConstructionContext
import akka.runtime.sdk.spi.A2aEndpointDescriptor
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Artifact
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Card
import akka.runtime.sdk.spi.A2aEndpointDescriptor.DataContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.PartContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Provider
import akka.runtime.sdk.spi.A2aEndpointDescriptor.RawContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Reply
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Response
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Skill
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Task
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskState
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskStatus
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TextContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.UrlContent
import akka.runtime.sdk.spi.A2aEndpointHandler
import akka.runtime.sdk.spi.ComponentOptions

/**
 * INTERNAL API
 */
@InternalApi
object A2aEndpointDescriptorFactory {

  /** What the SDK derives from the call for the request context of the endpoint. */
  final case class CallContext(callerId: Option[String], contextId: Option[String], sessionId: Option[String]) {
    def requireContextId(): String =
      contextId.getOrElse(throw new IllegalStateException("The context id is not available from getTask."))

    def requireSessionId(): String =
      sessionId.getOrElse(throw new IllegalStateException("The session id is not available from getTask."))
  }

  def callContext(context: A2aEndpointConstructionContext, contextId: Option[String]): CallContext = {
    val callerId = context.jwt
      .flatMap { claims =>
        claims.getStringClaim("sub").map(subject => s"jwt:${claims.getStringClaim("iss").getOrElse("")}:$subject")
      }
      .orElse(context.principal.service.map(service => s"service:$service"))
    // The caller picks the context id, so only a caller with an identity can have a session that lasts.
    val sessionId = contextId.map { conversation =>
      callerId match {
        case Some(id) => sessionIdFor(id, conversation)
        case None     => UUID.randomUUID().toString
      }
    }
    CallContext(callerId, contextId, sessionId)
  }

  private[impl] def sessionIdFor(callerId: String, contextId: String): String = {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(callerId.getBytes(StandardCharsets.UTF_8))
    digest.update(0.toByte)
    digest.update(contextId.getBytes(StandardCharsets.UTF_8))
    digest.digest().take(16).map(b => f"${b & 0xff}%02x").mkString
  }

  def apply[T <: AbstractA2aEndpoint](
      endpointClass: Class[T],
      instanceFactory: (A2aEndpointConstructionContext, CallContext) => T)(implicit
      sdkExecutor: ExecutionContext): A2aEndpointDescriptor = {

    val annotation = endpointClass.getAnnotation(classOf[A2aEndpoint])

    val skills = annotation.skills().toSeq.map { skill =>
      new Skill(skill.id(), skill.name(), skill.description(), skill.tags().toSeq, skill.examples().toSeq)
    }
    val duplicateSkillIds = skills.groupBy(_.id).collect { case (id, same) if same.size > 1 => id }
    if (duplicateSkillIds.nonEmpty)
      throw ValidationException(
        s"A2A skills with duplicated ids exist in ${endpointClass.getName}: [${duplicateSkillIds.mkString(", ")}], make sure that each skill has a unique id")

    val provider =
      if (annotation.providerOrganization().isBlank) None
      else Some(new Provider(annotation.providerOrganization(), annotation.providerUrl()))

    def handle(context: A2aEndpointConstructionContext, message: A2aEndpointDescriptor.Message): Future[Response] =
      Future {
        val call = callContext(context, Some(message.contextId))
        Telemetry.withCurrentContext(Option(context.telemetryContext)) {
          val response = instanceFactory(context, call).onMessage(toSdkMessage(message))
          if (response == null)
            throw new IllegalStateException(
              s"A2A endpoint [${endpointClass.getName}] returned null from onMessage, it must return a message or a task")
          toSpiResponse(response)
        }
      }

    def readTask(context: A2aEndpointConstructionContext, taskId: String): Future[Option[Task]] =
      Future {
        val call = callContext(context, None)
        Telemetry.withCurrentContext(Option(context.telemetryContext)) {
          val task = instanceFactory(context, call).getTask(taskId)
          if (task == null)
            throw new IllegalStateException(
              s"A2A endpoint [${endpointClass.getName}] returned null from getTask, it must return an Optional")
          task.toScala.map(toSpiTask)
        }
      }

    new A2aEndpointDescriptor(
      endpointPath = annotation.path(),
      implementationName = endpointClass.getName,
      componentOptions = new ComponentOptions(
        deriveAclOptions(Option(endpointClass.getAnnotation(classOf[Acl]))),
        deriveJWTOptions(Option(endpointClass.getAnnotation(classOf[JWT])), endpointClass.getCanonicalName)),
      card = new Card(annotation.name(), annotation.description(), annotation.version(), provider, skills),
      instanceFactory = context =>
        new A2aEndpointHandler {
          override def sendMessage(message: A2aEndpointDescriptor.Message): Future[Response] = handle(context, message)

          override def getTask(taskId: String): Future[Option[Task]] = readTask(context, taskId)
        },
      provided = false)
  }

  private def toSdkMessage(message: A2aEndpointDescriptor.Message): A2aUserMessage =
    new A2aUserMessage(
      message.messageId,
      message.contextId,
      message.parts.map(toSdkPart).asJava,
      message.metadata.asJava.asInstanceOf[java.util.Map[String, Object]])

  private def toSdkPart(part: A2aEndpointDescriptor.Part): A2aPart = {
    val content = part.content match {
      case text: TextContent => new A2aPart.Content.Text(text.text)
      case data: DataContent => new A2aPart.Content.Data(toJava(data.value))
      case url: UrlContent   => new A2aPart.Content.Url(url.url)
      case raw: RawContent   => new A2aPart.Content.Raw(raw.base64)
    }
    new A2aPart(
      content,
      part.mediaType.toJava,
      part.filename.toJava,
      part.metadata.asJava.asInstanceOf[java.util.Map[String, Object]])
  }

  // JSON values from the runtime are Scala maps and sequences
  private def toJava(value: Any): AnyRef = value match {
    case map: scala.collection.Map[_, _] =>
      val result = new java.util.LinkedHashMap[String, AnyRef]()
      map.foreach { case (key, v) => result.put(key.toString, toJava(v)) }
      result
    case seq: scala.collection.Iterable[_] =>
      val result = new java.util.ArrayList[AnyRef]()
      seq.foreach(v => result.add(toJava(v)))
      result
    case other => other.asInstanceOf[AnyRef]
  }

  private def toScala(value: Any): Any = value match {
    case map: java.util.Map[_, _]      => map.asScala.map { case (key, v) => key.toString -> toScala(v) }.toMap
    case list: java.util.Collection[_] => list.asScala.map(toScala).toVector
    case other                         => other
  }

  private def toSpiResponse(response: A2aResponse): Response = response match {
    case message: A2aAgentMessage => toSpiReply(message)
    case task: A2aTask            => toSpiTask(task)
  }

  private def toSpiReply(message: A2aAgentMessage): Reply =
    new Reply(toSpiParts(message.parts()), message.metadata().asScala.toMap[String, Any])

  private def toSpiTask(task: A2aTask): Task =
    new Task(
      task.taskId(),
      task.contextId(),
      new TaskStatus(toSpiState(task.status().state()), toSpiParts(task.status().message())),
      task.artifacts().asScala.toSeq.map(toSpiArtifact),
      task.metadata().asScala.toMap[String, Any])

  private def toSpiState(state: A2aTask.State): TaskState = state match {
    case A2aTask.State.SUBMITTED      => TaskState.Submitted
    case A2aTask.State.WORKING        => TaskState.Working
    case A2aTask.State.INPUT_REQUIRED => TaskState.InputRequired
    case A2aTask.State.AUTH_REQUIRED  => TaskState.AuthRequired
    case A2aTask.State.COMPLETED      => TaskState.Completed
    case A2aTask.State.FAILED         => TaskState.Failed
    case A2aTask.State.CANCELED       => TaskState.Canceled
    case A2aTask.State.REJECTED       => TaskState.Rejected
  }

  private def toSpiArtifact(artifact: A2aTask.Artifact): Artifact =
    new Artifact(artifact.artifactId(), artifact.name().toScala, toSpiParts(artifact.parts()))

  private def toSpiParts(parts: java.util.List[A2aPart]): Seq[A2aEndpointDescriptor.Part] =
    parts.asScala.toSeq.map(toSpiPart)

  private def toSpiPart(part: A2aPart): A2aEndpointDescriptor.Part = {
    val content: PartContent = part.content() match {
      case text: A2aPart.Content.Text => new TextContent(text.text())
      case data: A2aPart.Content.Data => new DataContent(toScala(data.value()))
      case url: A2aPart.Content.Url   => new UrlContent(url.url())
      case raw: A2aPart.Content.Raw   => new RawContent(raw.base64())
    }
    new A2aEndpointDescriptor.Part(
      content,
      part.mediaType().toScala,
      part.filename().toScala,
      part.metadata().asScala.toMap[String, Any])
  }
}
