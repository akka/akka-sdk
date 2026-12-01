/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.agent

import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._

import akka.annotation.InternalApi
import akka.javasdk.impl.remoteclient.RemoteClientAuthConfig
import akka.runtime.sdk.spi.SpiA2aClientSettings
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
    if (RemoteClientAuthConfig.httpUrl(cardUrl).isEmpty)
      throw invalid(name, s"[${keyPath(name, "card-url")}] must be an http or https URL")

    new SpiA2aClientSettings(
      cardUrl,
      RemoteClientAuthConfig.auth(c, keyPath(name, _), invalid(name, _)),
      allowedHosts(name, c),
      requestTimeout(name, c))
  }

  private def allowedHosts(name: String, c: Config): Set[String] =
    if (!c.hasPath("allowed-hosts")) Set.empty
    else
      c.getStringList("allowed-hosts").asScala.toSeq.map(_.trim).toSet.map(checkedHost(name, _))

  private def checkedHost(name: String, entry: String): String = {
    if (entry.isEmpty || entry.exists(ch => ch == '/' || ch.isWhitespace))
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
