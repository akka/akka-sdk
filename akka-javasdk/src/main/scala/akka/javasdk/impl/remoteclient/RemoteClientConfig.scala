/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.remoteclient

import java.util.Locale

import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._
import scala.util.control.NonFatal

import akka.annotation.InternalApi
import akka.http.scaladsl.model.Uri
import akka.runtime.sdk.spi.SpiRemoteClientAuth
import com.typesafe.config.Config
import com.typesafe.config.ConfigUtil
import com.typesafe.config.ConfigValueType

/**
 * INTERNAL API
 *
 * Reads the remote clients of one kind, such as the remote MCP servers, from the configuration sections under `path`. A
 * mistake fails with a message that names the configuration key to change, and never holds a credential or a URL, which
 * can hold a key in its query.
 *
 * @param kind
 *   what a remote client is called in messages, such as "remote MCP server"
 */
@InternalApi
private[impl] final class RemoteClientConfig(kind: String, path: String) {

  /** The full path of a key of the remote client. */
  def keyPath(name: String, key: String): String =
    path + "." + ConfigUtil.joinPath(name) + (if (key.isEmpty) "" else s".$key")

  def invalid(name: String, problem: String): IllegalArgumentException =
    new IllegalArgumentException(s"The $kind [$name] is not valid: $problem")

  /** The section of each remote client, by name. */
  def sections(applicationConf: Config): Seq[(String, Config)] =
    if (!applicationConf.hasPath(path)) Seq.empty
    else {
      val clients = applicationConf.getConfig(path)
      clients.root().keySet().asScala.toSeq.map { name =>
        if (clients.root().get(name).valueType() != ConfigValueType.OBJECT)
          throw invalid(name, s"[${keyPath(name, "")}] must be a configuration section")
        name -> clients.getConfig(ConfigUtil.quoteString(name))
      }
    }

  def auth(name: String, client: Config): SpiRemoteClientAuth =
    if (!client.hasPath("auth")) SpiRemoteClientAuth.NoAuth
    else {
      val a = client.getConfig("auth")
      def required(key: String): String = {
        val value = if (a.hasPath(key)) a.getString(key) else ""
        if (value.isEmpty)
          throw invalid(name, s"[${keyPath(name, s"auth.$key")}] is not set or is empty")
        value
      }
      required("type").toLowerCase(Locale.ROOT) match {
        case "none"              => SpiRemoteClientAuth.NoAuth
        case "bearer"            => new SpiRemoteClientAuth.Bearer(required("token"))
        case "header"            => new SpiRemoteClientAuth.Header(required("header-name"), required("header-value"))
        case "workload-identity" => SpiRemoteClientAuth.WorkloadIdentity
        case other =>
          throw invalid(
            name,
            s"[${keyPath(name, "auth.type")}] is [$other], expected none, bearer, header or workload-identity")
      }
    }

  /** The URL of `key`, an absolute http or https URL. Credentials only go over HTTPS. */
  def url(name: String, client: Config, key: String, auth: SpiRemoteClientAuth): Uri = {
    val uri =
      try Uri(client.getString(key))
      catch { case NonFatal(_) => Uri.Empty }
    if ((uri.scheme != "http" && uri.scheme != "https") || uri.authority.host.isEmpty)
      throw invalid(name, s"[${keyPath(name, key)}] must be an http or https URL")
    if (auth != SpiRemoteClientAuth.NoAuth && uri.scheme != "https")
      throw invalid(name, s"[${keyPath(name, key)}] must be an https URL when [${keyPath(name, "auth")}] is set")
    uri
  }

  def requestTimeout(name: String, client: Config): Option[FiniteDuration] =
    if (!client.hasPath("request-timeout")) None
    else {
      val timeout = client.getDuration("request-timeout")
      if (timeout.isZero || timeout.isNegative)
        throw invalid(name, s"[${keyPath(name, "request-timeout")}] must be greater than zero")
      Some(timeout.toScala)
    }
}
