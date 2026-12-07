/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.grpc

import java.util.Locale

import akka.annotation.InternalApi
import akka.javasdk.impl.remoteclient.RemoteClientConfig
import akka.runtime.sdk.spi.SpiGrpcClientSettings
import com.typesafe.config.Config

/**
 * INTERNAL API
 *
 * Reads the remote gRPC servers from `akka.javasdk.grpc-client.servers` and checks them, so that a mistake fails the
 * start of the service and names the key to change. A server without `host` counts as not configured, as the value can
 * come from an optional environment variable.
 */
@InternalApi
private[impl] object RemoteGrpcSettings {

  private val servers = new RemoteClientConfig("remote gRPC server", "akka.javasdk.grpc-client.servers")

  // gRPC only accepts these characters in the name of a text header, and keeps the suffix for binary values.
  private val HeaderName = "[a-z0-9_.-]+".r

  private val HostName = "[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?".r

  def fromConfig(applicationConf: Config, testMode: Boolean = false): Map[String, SpiGrpcClientSettings] =
    servers
      .sections(applicationConf)
      .collect { case (name, c) if c.hasPath("host") => name -> serverSettings(name, c, testMode) }
      .toMap

  private def serverSettings(name: String, c: Config, testMode: Boolean): SpiGrpcClientSettings = {
    val auth = servers.auth(name, c, testMode)
    val host = c.getString("host")
    if (!HostName.matches(host))
      throw servers.invalid(
        name,
        s"[${servers.keyPath(name, "host")}] must be a host name or an IPv4 address, without a scheme, a port or a path")
    val port = if (c.hasPath("port")) c.getInt("port") else 443
    if (port < 1 || port > 65535)
      throw servers.invalid(name, s"[${servers.keyPath(name, "port")}] must be a port from 1 to 65535")
    val useTls = !c.hasPath("use-tls") || c.getBoolean("use-tls")
    if (servers.setsCredentials(c, auth) && !useTls)
      throw servers.invalid(
        name,
        s"[${servers.keyPath(name, "auth")}] sets credentials, which only go over TLS, " +
        s"but [${servers.keyPath(name, "use-tls")}] is false")
    // from the configuration, as a test can have the name of the header without its value
    if (servers.authType(c).contains("header")) {
      val headerName = c.getString("auth.header-name").toLowerCase(Locale.ROOT)
      if (!HeaderName.matches(headerName) || headerName.endsWith("-bin"))
        throw servers.invalid(
          name,
          s"[${servers.keyPath(name, "auth.header-name")}] is not a name of a gRPC text header")
    }
    new SpiGrpcClientSettings(host, port, useTls, auth)
  }
}
