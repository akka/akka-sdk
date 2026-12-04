/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.agent

import scala.jdk.CollectionConverters._

import akka.annotation.InternalApi
import akka.javasdk.impl.remoteclient.RemoteClientConfig
import akka.runtime.sdk.spi.SpiA2aClientSettings
import com.typesafe.config.Config

/**
 * INTERNAL API
 *
 * Reads the remote A2A agents from `akka.javasdk.agent.a2a-client.agents` and checks them, so that a mistake fails the
 * start of the service and names the key to change. An agent without `card-url` counts as not configured, as the value
 * can come from an optional environment variable.
 */
@InternalApi
private[impl] object RemoteA2aSettings {

  private val agents = new RemoteClientConfig("remote A2A agent", "akka.javasdk.agent.a2a-client.agents")

  // host or host:port, without a scheme, a path or a wildcard
  private val HostPattern = """([^\s/:*?#@\[\]]+|\[[0-9a-fA-F:.]+\])(:\d{1,5})?""".r

  def fromConfig(applicationConf: Config, testMode: Boolean = false): Map[String, SpiA2aClientSettings] =
    agents
      .sections(applicationConf)
      .collect { case (name, c) if c.hasPath("card-url") => name -> agentSettings(name, c, testMode) }
      .toMap

  private def agentSettings(name: String, c: Config, testMode: Boolean): SpiA2aClientSettings = {
    val auth = agents.auth(name, c, testMode)
    agents.url(name, c, "card-url", auth)
    new SpiA2aClientSettings(c.getString("card-url"), auth, allowedHosts(name, c), agents.requestTimeout(name, c))
  }

  private def allowedHosts(name: String, c: Config): Set[String] =
    if (!c.hasPath("allowed-hosts")) Set.empty
    else
      c.getStringList("allowed-hosts").asScala.toSeq.map(_.trim).toSet.map(checkedHost(name, _))

  private def checkedHost(name: String, entry: String): String = {
    if (!HostPattern.matches(entry))
      throw agents.invalid(
        name,
        s"an entry of [${agents.keyPath(name, "allowed-hosts")}] must be a host or host:port, without a scheme or a path")
    entry
  }
}
