/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.agent

import akka.annotation.InternalApi
import akka.javasdk.impl.remoteclient.RemoteClientConfig
import akka.runtime.sdk.spi.SpiMcpClientSettings
import akka.runtime.sdk.spi.SpiRemoteClientAuth
import com.typesafe.config.Config

/**
 * INTERNAL API
 *
 * Reads the remote MCP servers from `akka.javasdk.agent.mcp-client.servers` and checks them, so that a mistake fails
 * the start of the service and names the key to change. A server without `url` counts as not configured, as the value
 * can come from an optional environment variable.
 */
@InternalApi
private[impl] object RemoteMcpSettings {

  private val servers = new RemoteClientConfig("remote MCP server", "akka.javasdk.agent.mcp-client.servers")

  def fromConfig(applicationConf: Config, testMode: Boolean = false): Map[String, SpiMcpClientSettings] =
    servers
      .sections(applicationConf)
      .collect { case (name, c) if c.hasPath("url") => name -> serverSettings(name, c, testMode) }
      .toMap

  private def serverSettings(name: String, c: Config, testMode: Boolean): SpiMcpClientSettings = {
    val auth = servers.auth(name, c, testMode)
    servers.url(name, c, "url", auth)
    val url = c.getString("url")
    // With the legacy SSE transport the server chooses the URL that requests go to.
    if (auth != SpiRemoteClientAuth.NoAuth && (url.endsWith("sse") || url.endsWith("sse/")))
      throw servers.invalid(
        name,
        s"[${servers.keyPath(name, "auth")}] is not supported for [${servers.keyPath(name, "url")}] " +
        "with the legacy SSE transport")
    new SpiMcpClientSettings(url, auth, servers.requestTimeout(name, c))
  }
}
