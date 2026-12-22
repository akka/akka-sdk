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
import akka.javasdk.a2a.A2aMessage
import akka.javasdk.a2a.A2aPart
import akka.javasdk.a2a.A2aReply
import akka.javasdk.a2a.AbstractA2aEndpoint
import akka.javasdk.annotations.Acl
import akka.javasdk.annotations.JWT
import akka.javasdk.annotations.a2a.A2aEndpoint
import akka.javasdk.impl.AclDescriptorFactory.deriveAclOptions
import akka.javasdk.impl.JwtDescriptorFactory.deriveJWTOptions
import akka.javasdk.impl.telemetry.Telemetry
import akka.runtime.sdk.spi.A2aEndpointConstructionContext
import akka.runtime.sdk.spi.A2aEndpointDescriptor
import akka.runtime.sdk.spi.A2aEndpointDescriptor.AgentMessage
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Card
import akka.runtime.sdk.spi.A2aEndpointDescriptor.DataContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.PartContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Provider
import akka.runtime.sdk.spi.A2aEndpointDescriptor.RawContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Response
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Skill
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Task
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TextContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.UrlContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.UserMessage
import akka.runtime.sdk.spi.A2aEndpointHandler
import akka.runtime.sdk.spi.ComponentOptions

/**
 * INTERNAL API
 */
@InternalApi
object A2aEndpointDescriptorFactory {

  /** What the SDK derives from the call for the request context of the endpoint. */
  final case class CallContext(callerId: Option[String], contextId: String, sessionId: String)

  def callContext(context: A2aEndpointConstructionContext, contextId: String): CallContext = {
    val callerId = context.jwt
      .flatMap { claims =>
        claims
          .getStringClaim("sub")
          .map(subject => s"jwt:${escape(claims.getStringClaim("iss").getOrElse(""))}:${escape(subject)}")
      }
      .orElse(
        context.principal.callerService.filter(_.local).map(_.service).map(service => s"service:${escape(service)}"))
      .orElse(if (context.principal.source.contains("self")) Some("self") else None)
    // The caller picks the context id, so only a caller with an identity can have a session that lasts.
    val sessionId = callerId match {
      case Some(id) => sessionIdFor(id, contextId)
      case None     => UUID.randomUUID().toString
    }
    CallContext(callerId, contextId, sessionId)
  }

  // ':' separates the parts of a caller id and NUL separates the caller id from the context id, so
  // they must not appear inside a part
  private def escape(part: String): String =
    part.replace("%", "%25").replace(":", "%3A").replace("\u0000", "%00")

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

    endpointClass.getDeclaredMethods.foreach { method =>
      if (method.getAnnotation(classOf[Acl]) != null || method.getAnnotation(classOf[JWT]) != null)
        throw ValidationException(
          s"A2A endpoints do not support @Acl or @JWT on methods, found on [${endpointClass.getName}.${method.getName}]. Only the class level annotations are supported.")
    }

    val skills = annotation.skills().toSeq.map { skill =>
      new Skill(skill.id(), skill.name(), skill.description(), skill.tags().toSeq, skill.examples().toSeq)
    }
    val duplicateSkillIds = skills.groupBy(_.id).collect { case (id, same) if same.size > 1 => id }
    if (duplicateSkillIds.nonEmpty)
      throw ValidationException(
        s"A2A skills with duplicated ids exist in ${endpointClass.getName}: [${duplicateSkillIds.mkString(", ")}], make sure that each skill has a unique id")

    if (annotation.providerOrganization().isBlank != annotation.providerUrl().isBlank)
      throw ValidationException(
        s"@A2aEndpoint on ${endpointClass.getName} must set both providerOrganization and providerUrl, or neither")

    val provider =
      if (annotation.providerOrganization().isBlank) None
      else Some(new Provider(annotation.providerOrganization(), annotation.providerUrl()))

    def handle(context: A2aEndpointConstructionContext, message: UserMessage): Future[Response] =
      Future {
        val call = callContext(context, message.contextId)
        Telemetry.withCurrentContext(Option(context.telemetryContext)) {
          val reply = instanceFactory(context, call).onMessage(toSdkMessage(message))
          if (reply == null)
            throw new IllegalStateException(
              s"A2A endpoint [${endpointClass.getName}] returned null from onMessage, it must return a reply")
          toSpiReply(reply)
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
          override def sendMessage(message: UserMessage): Future[Response] = handle(context, message)
          // the endpoint only answers with messages, so there are no tasks
          override def getTask(id: String): Future[Option[Task]] = Future.successful(None)
        },
      provided = false)
  }

  private def toSdkMessage(message: UserMessage): A2aMessage =
    new A2aMessage(
      message.messageId,
      message.contextId,
      message.parts.map(toSdkPart).asJava,
      toJavaMap(message.metadata))

  private def toSdkPart(part: A2aEndpointDescriptor.Part): A2aPart = {
    val content = part.content match {
      case text: TextContent => new A2aPart.Content.Text(text.text)
      case data: DataContent => new A2aPart.Content.Data(toJava(data.value))
      case url: UrlContent   => new A2aPart.Content.Url(url.url)
      case raw: RawContent   => new A2aPart.Content.Raw(raw.base64)
      case other             => new A2aPart.Content.Unknown(other.getClass.getSimpleName)
    }
    new A2aPart(content, part.mediaType.toJava, part.filename.toJava, toJavaMap(part.metadata))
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

  private def toJavaMap(map: Map[String, Any]): java.util.Map[String, Object] =
    toJava(map).asInstanceOf[java.util.Map[String, Object]]

  private def toScalaMap(map: java.util.Map[String, Object]): Map[String, Any] =
    toScala(map).asInstanceOf[Map[String, Any]]

  private def toScala(value: Any): Any = value match {
    case map: java.util.Map[_, _]      => map.asScala.map { case (key, v) => key.toString -> toScala(v) }.toMap
    case list: java.util.Collection[_] => list.asScala.map(toScala).toVector
    case other                         => other
  }

  private def toSpiReply(reply: A2aReply): AgentMessage =
    new AgentMessage(reply.parts().asScala.toSeq.map(toSpiPart), toScalaMap(reply.metadata()))

  private def toSpiPart(part: A2aPart): A2aEndpointDescriptor.Part = {
    val content: PartContent = part.content() match {
      case text: A2aPart.Content.Text => new TextContent(text.text())
      case data: A2aPart.Content.Data => new DataContent(toScala(data.value()))
      case url: A2aPart.Content.Url   => new UrlContent(url.url())
      case raw: A2aPart.Content.Raw   => new RawContent(raw.base64())
      case _: A2aPart.Content.Unknown =>
        throw new IllegalArgumentException("A2aPart.Content.Unknown cannot be used in a reply")
    }
    new A2aEndpointDescriptor.Part(
      content,
      part.mediaType().toScala,
      part.filename().toScala,
      toScalaMap(part.metadata()))
  }
}
