/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.agent

import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._

import akka.annotation.InternalApi
import akka.javasdk.impl.remoteclient.RemoteClientAuthConfig
import akka.runtime.sdk.spi.SpiMcpClientSettings
import akka.runtime.sdk.spi.SpiRemoteClientAuth
import com.typesafe.config.Config
import com.typesafe.config.ConfigUtil
import com.typesafe.config.ConfigValueType

/**
 * INTERNAL API
 *
 * Reads the remote MCP servers from `akka.javasdk.agent.mcp-client.servers` and checks them, so that a mistake fails
 * the start of the service and names the key to change. A server without `url` counts as not configured, as the value
 * can come from an optional environment variable.
 */
@InternalApi
private[impl] object RemoteMcpSettings {

  private val ServersPath = "akka.javasdk.agent.mcp-client.servers"

  def fromConfig(applicationConf: Config): Map[String, SpiMcpClientSettings] =
    if (!applicationConf.hasPath(ServersPath)) Map.empty
    else {
      val servers = applicationConf.getConfig(ServersPath)
      servers
        .root()
        .keySet()
        .asScala
        .toSeq
        .flatMap { name =>
          if (servers.root().get(name).valueType() != ConfigValueType.OBJECT)
            throw invalid(name, s"[${keyPath(name, "")}] must be a configuration section")
          val c = servers.getConfig(ConfigUtil.quoteString(name))
          if (c.hasPath("url")) Some(name -> serverSettings(name, c)) else None
        }
        .toMap
    }

  private def keyPath(name: String, key: String): String =
    ConfigUtil.joinPath("akka", "javasdk", "agent", "mcp-client", "servers", name) + (if (key.isEmpty) "" else s".$key")

  private def invalid(name: String, problem: String): IllegalArgumentException =
    new IllegalArgumentException(s"The remote MCP server [$name] is not valid: $problem")

  private def serverSettings(name: String, c: Config): SpiMcpClientSettings = {
    val url = c.getString("url")
    // The messages never hold the URL, which can hold a key in its query.
    val uri = RemoteClientAuthConfig
      .httpUrl(url)
      .getOrElse(throw invalid(name, s"[${keyPath(name, "url")}] must be an http or https URL"))
    val auth = RemoteClientAuthConfig.auth(c, keyPath(name, _), invalid(name, _))
    if (auth != SpiRemoteClientAuth.NoAuth) {
      if (!RemoteClientAuthConfig.isHttps(uri))
        throw invalid(name, s"[${keyPath(name, "url")}] must be an https URL when [${keyPath(name, "auth")}] is set")
      // With the legacy SSE transport the server chooses the URL that requests go to.
      if (url.endsWith("sse") || url.endsWith("sse/"))
        throw invalid(
          name,
          s"[${keyPath(name, "auth")}] is not supported for [${keyPath(name, "url")}] with the legacy SSE transport")
    }
    new SpiMcpClientSettings(url, auth, requestTimeout(name, c))
  }

  private def requestTimeout(name: String, c: Config) =
    if (!c.hasPath("request-timeout")) None
    else {
      val timeout = c.getDuration("request-timeout")
      if (timeout.isZero || timeout.isNegative)
        throw invalid(name, s"[${keyPath(name, "request-timeout")}] must be greater than zero")
      Some(timeout.toScala)
    }
}
