/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.agent

import java.net.URI
import java.util.Locale

import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._
import scala.util.control.NonFatal

import akka.annotation.InternalApi
import akka.runtime.sdk.spi.SpiA2aClientSettings
import akka.runtime.sdk.spi.SpiRemoteClientAuth
import com.typesafe.config.Config
import com.typesafe.config.ConfigUtil
import com.typesafe.config.ConfigValueType

/**
 * INTERNAL API
 *
 * Reads the remote A2A agents from `akka.javasdk.agent.a2a-client.agents` and checks them, so that a mistake fails the
 * start of the service and names the key to change. An agent without `card-url` counts as not configured, as the value
 * can come from an optional environment variable.
 */
@InternalApi
private[impl] object RemoteA2aSettings {

  private val AgentsPath = "akka.javasdk.agent.a2a-client.agents"

  // host or host:port, without a scheme, user info, a path or a wildcard
  private val HostPattern = """(?:[^\s/:*?#@\[\]]+|\[[0-9a-fA-F:.]+\])(?::(\d{1,5}))?""".r

  private def isPort(port: Int): Boolean = port >= 1 && port <= 65535

  private def isHostAndPort(value: String): Boolean = value match {
    case HostPattern(port) => port == null || isPort(port.toInt)
    case _                 => false
  }

  def fromConfig(applicationConf: Config): Map[String, SpiA2aClientSettings] =
    if (!applicationConf.hasPath(AgentsPath)) Map.empty
    else {
      val agents = applicationConf.getConfig(AgentsPath)
      agents
        .root()
        .keySet()
        .asScala
        .toSeq
        .flatMap { name =>
          if (agents.root().get(name).valueType() != ConfigValueType.OBJECT)
            throw invalid(name, s"[${keyPath(name, "")}] must be a configuration section")
          val c = agents.getConfig(ConfigUtil.quoteString(name))
          if (c.hasPath("card-url")) Some(name -> agentSettings(name, c)) else None
        }
        .toMap
    }

  private def keyPath(name: String, key: String): String =
    ConfigUtil.joinPath("akka", "javasdk", "agent", "a2a-client", "agents", name) + (if (key.isEmpty) "" else s".$key")

  private def invalid(name: String, problem: String): IllegalArgumentException =
    new IllegalArgumentException(s"The remote A2A agent [$name] is not valid: $problem")

  private def agentSettings(name: String, c: Config): SpiA2aClientSettings = {
    val cardUrl = c.getString("card-url")
    // The messages never hold the URL, which can hold a key in its query.
    val uri =
      try Some(new URI(cardUrl))
      catch { case NonFatal(_) => None }
    val scheme = uri.flatMap(u => Option(u.getScheme)).map(_.toLowerCase(Locale.ROOT))
    // The raw authority is checked, as getHost is null for a host with an underscore, such as a compose service name.
    val validAuthority = uri.flatMap(u => Option(u.getRawAuthority)).exists(isHostAndPort)
    if (!(scheme.exists(s => s == "http" || s == "https") && validAuthority))
      throw invalid(
        name,
        s"[${keyPath(name, "card-url")}] must be an http or https URL with a host and an optional port, " +
        "and without user info")

    val agentAuth = auth(name, c)
    if (scheme.contains("http") && agentAuth != SpiRemoteClientAuth.NoAuth)
      throw invalid(
        name,
        s"[${keyPath(name, "auth")}] sets credentials, which only go over HTTPS, " +
        s"but [${keyPath(name, "card-url")}] is not an https URL")

    new SpiA2aClientSettings(cardUrl, agentAuth, allowedHosts(name, c), requestTimeout(name, c))
  }

  private def auth(name: String, c: Config): SpiRemoteClientAuth =
    if (!c.hasPath("auth")) SpiRemoteClientAuth.NoAuth
    else {
      val a = c.getConfig("auth")
      def required(key: String): String = {
        val value = if (a.hasPath(key)) a.getString(key) else ""
        if (value.isEmpty)
          throw invalid(name, s"[${keyPath(name, s"auth.$key")}] is not set or is empty")
        value
      }
      required("type").toLowerCase(Locale.ROOT) match {
        case "none"   => SpiRemoteClientAuth.NoAuth
        case "bearer" => new SpiRemoteClientAuth.Bearer(required("token"))
        case "header" => new SpiRemoteClientAuth.Header(required("header-name"), required("header-value"))
        case other =>
          throw invalid(name, s"[${keyPath(name, "auth.type")}] is [$other], expected none, bearer or header")
      }
    }

  private def allowedHosts(name: String, c: Config): Set[String] =
    if (!c.hasPath("allowed-hosts")) Set.empty
    else
      c.getStringList("allowed-hosts").asScala.toSeq.map(_.trim).toSet.map(checkedHost(name, _))

  private def checkedHost(name: String, entry: String): String = {
    if (!isHostAndPort(entry))
      throw invalid(
        name,
        s"an entry of [${keyPath(name, "allowed-hosts")}] must be a host or host:port, without a scheme or a path")
    entry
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
