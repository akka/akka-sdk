/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.http

import akka.annotation.InternalApi
import akka.javasdk.impl.remoteclient.RemoteClientConfig
import akka.runtime.sdk.spi.SpiHttpClientSettings
import com.typesafe.config.Config

/**
 * INTERNAL API
 *
 * Reads the remote HTTP servers from `akka.javasdk.http-client.servers` and checks them, so that a mistake fails the
 * start of the service and names the key to change. A server without `url` counts as not configured, as the value can
 * come from an optional environment variable.
 */
@InternalApi
private[impl] object RemoteHttpSettings {

  private val servers = new RemoteClientConfig("remote HTTP server", "akka.javasdk.http-client.servers")

  def fromConfig(applicationConf: Config, testMode: Boolean = false): Map[String, SpiHttpClientSettings] =
    servers
      .sections(applicationConf)
      .collect { case (name, c) if c.hasPath("url") => name -> serverSettings(name, c, testMode) }
      .toMap

  private def serverSettings(name: String, c: Config, testMode: Boolean): SpiHttpClientSettings = {
    val auth = servers.auth(name, c, testMode)
    val uri = servers.url(name, c, "url", auth)
    // The path of a request is appended to the URL.
    if (uri.rawQueryString.isDefined || uri.fragment.isDefined)
      throw servers.invalid(name, s"[${servers.keyPath(name, "url")}] must not have a query or a fragment")
    new SpiHttpClientSettings(c.getString("url"), auth)
  }
}
