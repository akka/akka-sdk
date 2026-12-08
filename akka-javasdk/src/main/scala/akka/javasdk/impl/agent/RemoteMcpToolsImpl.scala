/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.agent

import java.time.{ Duration => JDuration }
import java.util
import java.util.function.Predicate

import scala.concurrent.duration.Duration
import scala.concurrent.duration.FiniteDuration
import scala.jdk.DurationConverters.JavaDurationOps

import akka.annotation.InternalApi
import akka.http.javadsl.model.HttpHeader
import akka.javasdk.agent.RemoteMcpTools

/**
 * INTERNAL API
 */
@InternalApi
final case class RemoteMcpToolsImpl(
    address: RemoteMcpToolsImpl.Address,
    toolNameFilter: Option[Predicate[String]],
    interceptor: Option[RemoteMcpTools.ToolInterceptor],
    additionalClientHeaders: Seq[HttpHeader],
    timeout: FiniteDuration)
    extends RemoteMcpTools {

  def this(serverUri: String) =
    this(RemoteMcpToolsImpl.Url(serverUri), None, None, Seq.empty, Duration.Zero)

  override def withToolNameFilter(toolNameFilter: Predicate[String]): RemoteMcpTools =
    copy(toolNameFilter = Some(toolNameFilter))

  override def withAllowedToolNames(allowedToolNames: util.Set[String]): RemoteMcpTools =
    copy(toolNameFilter = Some(allowedToolNames.contains))

  override def withAllowedToolNames(allowedToolName: String, moreAllowedToolNames: String*): RemoteMcpTools = {
    val names = (allowedToolName +: moreAllowedToolNames).toSet
    copy(toolNameFilter = Some(names.contains _))
  }

  override def withToolInterceptor(interceptor: RemoteMcpTools.ToolInterceptor): RemoteMcpTools =
    copy(interceptor = Some(interceptor))

  override def addClientHeader(header: HttpHeader): RemoteMcpTools =
    copy(additionalClientHeaders = additionalClientHeaders :+ header)

  override def withTimeout(timeout: JDuration): RemoteMcpTools =
    copy(timeout = timeout.toScala)

}

/**
 * INTERNAL API
 */
@InternalApi
object RemoteMcpToolsImpl {

  /** Where the server is: a URL from code, or the name of a server of the configuration. */
  sealed trait Address
  final case class Url(url: String) extends Address
  final case class Named(name: String) extends Address

  /** The tools of a server of the configuration, by its name there. */
  def named(serverName: String): RemoteMcpToolsImpl = {
    if (serverName == null || serverName.isEmpty)
      throw new IllegalArgumentException("The name of a remote MCP server must not be empty")
    RemoteMcpToolsImpl(Named(serverName), None, None, Seq.empty, Duration.Zero)
  }
}
