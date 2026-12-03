/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.remoteclient

import java.net.URI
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
import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 *
 * Reads the remote clients of one kind, such as the remote A2A agents, from the configuration sections under `path`. A
 * mistake fails with a message that names the configuration key to change, and never holds a credential or a URL, which
 * can hold a key in its query.
 *
 * @param kind
 *   what a remote client is called in messages, such as "remote A2A agent"
 */
@InternalApi
private[impl] object RemoteClientConfig {

  // host or host:port, without a scheme, user info, a path or a wildcard
  private val HostPattern = """(?:[^\s/:*?#@\[\]]+|\[[0-9a-fA-F:.]+\])(?::(\d{1,5}))?""".r

  private def isPort(port: Int): Boolean = port >= 1 && port <= 65535

  def isHostAndPort(value: String): Boolean = value match {
    case HostPattern(port) => port == null || isPort(port.toInt)
    case _                 => false
  }
}

/**
 * INTERNAL API
 */
@InternalApi
private[impl] final class RemoteClientConfig(kind: String, path: String) {

  private val log = LoggerFactory.getLogger(classOf[RemoteClientConfig])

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

  /**
   * @param testMode
   *   a test often has no value for a credential, such as a token from an environment variable. In a test, a credential
   *   without a value is a warning, and the remote client has no credentials.
   */
  def auth(name: String, client: Config, testMode: Boolean = false): SpiRemoteClientAuth =
    if (!client.hasPath("auth")) SpiRemoteClientAuth.NoAuth
    else {
      val a = client.getConfig("auth")
      def value(key: String): Option[String] = Option.when(a.hasPath(key))(a.getString(key)).filter(_.nonEmpty)
      def notSet(key: String): String = s"[${keyPath(name, s"auth.$key")}] is not set or is empty"

      def withValues(keys: String*)(auth: Seq[String] => SpiRemoteClientAuth): SpiRemoteClientAuth =
        keys.find(value(_).isEmpty) match {
          case None => auth(keys.flatMap(value))
          case Some(key) if testMode =>
            log.warn("The {} [{}] has no credentials in this test: {}", kind, name, notSet(key))
            SpiRemoteClientAuth.NoAuth
          case Some(key) => throw invalid(name, notSet(key))
        }

      value("type").getOrElse(throw invalid(name, notSet("type"))).toLowerCase(Locale.ROOT) match {
        case "none"   => SpiRemoteClientAuth.NoAuth
        case "bearer" => withValues("token")(v => new SpiRemoteClientAuth.Bearer(v.head))
        case "header" => withValues("header-name", "header-value")(v => new SpiRemoteClientAuth.Header(v(0), v(1)))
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
    // The raw authority is checked too, as credentials only go in `auth` and not in the user info of the URL.
    val validAuthority =
      try Option(new URI(client.getString(key)).getRawAuthority).exists(RemoteClientConfig.isHostAndPort)
      catch { case NonFatal(_) => false }
    if ((uri.scheme != "http" && uri.scheme != "https") || uri.authority.host.isEmpty || !validAuthority)
      throw invalid(
        name,
        s"[${keyPath(name, key)}] must be an http or https URL with a host and an optional port, " +
        "and without user info")
    if (auth != SpiRemoteClientAuth.NoAuth && uri.scheme != "https")
      throw invalid(
        name,
        s"[${keyPath(name, "auth")}] sets credentials, which only go over HTTPS, " +
        s"but [${keyPath(name, key)}] is not an https URL")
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
