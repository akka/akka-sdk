/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.remoteclient

import java.net.URI
import java.util.Locale

import scala.util.control.NonFatal

import akka.annotation.InternalApi
import akka.runtime.sdk.spi.SpiRemoteClientAuth
import com.typesafe.config.Config

/**
 * INTERNAL API
 *
 * Reads the `auth` section of a remote client, such as a remote MCP server. The messages name the configuration key to
 * change, and never hold a credential or a URL.
 */
@InternalApi
private[impl] object RemoteClientAuthConfig {

  /**
   * @param client
   *   the configuration of the remote client
   * @param keyPath
   *   the full path of a key of the remote client, for messages
   * @param invalid
   *   the exception for a problem with the remote client
   */
  def auth(
      client: Config,
      keyPath: String => String,
      invalid: String => IllegalArgumentException): SpiRemoteClientAuth =
    if (!client.hasPath("auth")) SpiRemoteClientAuth.NoAuth
    else {
      val a = client.getConfig("auth")
      def required(key: String): String = {
        val value = if (a.hasPath(key)) a.getString(key) else ""
        if (value.isEmpty)
          throw invalid(s"[${keyPath(s"auth.$key")}] is not set or is empty")
        value
      }
      required("type").toLowerCase(Locale.ROOT) match {
        case "none"              => SpiRemoteClientAuth.NoAuth
        case "bearer"            => new SpiRemoteClientAuth.Bearer(required("token"))
        case "header"            => new SpiRemoteClientAuth.Header(required("header-name"), required("header-value"))
        case "workload-identity" => SpiRemoteClientAuth.WorkloadIdentity
        case other =>
          throw invalid(s"[${keyPath("auth.type")}] is [$other], expected none, bearer, header or workload-identity")
      }
    }

  /** The URL when it is an absolute http or https URL. */
  def httpUrl(url: String): Option[URI] =
    try Some(new URI(url)).filter(u =>
      u.getHost != null && Option(u.getScheme).exists(s => s.equalsIgnoreCase("http") || s.equalsIgnoreCase("https")))
    catch { case NonFatal(_) => None }

  def isHttps(url: URI): Boolean = "https".equalsIgnoreCase(url.getScheme)
}
