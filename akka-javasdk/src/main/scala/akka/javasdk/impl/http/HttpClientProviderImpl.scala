/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.http

import java.net.InetSocketAddress
import java.util.concurrent.Executor

import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import scala.util.Try
import scala.util.control.NonFatal

import akka.actor.typed.ActorSystem
import akka.annotation.InternalApi
import akka.discovery.Discovery
import akka.http.javadsl.model.HttpHeader
import akka.http.javadsl.model.HttpRequest
import akka.http.javadsl.model.HttpResponse
import akka.http.javadsl.model.Uri
import akka.http.javadsl.model.headers.RawHeader
import akka.http.scaladsl.ClientTransport
import akka.http.scaladsl.settings.ClientConnectionSettings
import akka.http.scaladsl.settings.ConnectionPoolSettings
import akka.javasdk.http.HttpClient
import akka.javasdk.http.HttpClientProvider
import akka.javasdk.impl.ServiceAddress
import akka.javasdk.impl.Settings
import akka.javasdk.impl.backoffice.BackofficeAccessTokenCache
import akka.runtime.sdk.spi.DeploymentInfo
import akka.runtime.sdk.spi.SpiHttpClientSettings
import akka.runtime.sdk.spi.SpiRemoteClientAuth
import akka.runtime.sdk.spi.SpiRemoteClientCredentials
import akka.runtime.sdk.spi.SpiSpiffeContext
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.{ Context => OtelContext }
import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 */
@InternalApi
private[akka] final class HttpClientProviderImpl(
    system: ActorSystem[_],
    telemetryContext: Option[OtelContext],
    remoteIdentificationHeader: Option[RawHeader],
    settings: Settings,
    deploymentInfo: DeploymentInfo,
    sdkExecutor: Executor,
    connectionPoolSettings: Option[ConnectionPoolSettings] = None,
    // Only populated by the testkit; production and dev-mode runners use the default no-op lookup.
    httpMockLookup: String => Option[java.util.function.Function[HttpRequest, HttpResponse]] = _ => None,
    callerSpiffeHeader: Option[RawHeader] = None,
    // Set by forPlatformService, service names are then resolved in that platform service
    platformService: Option[String] = None,
    servers: HttpClientProviderImpl.Servers = HttpClientProviderImpl.Servers.Empty)
    extends HttpClientProvider {

  private val log = LoggerFactory.getLogger(classOf[HttpClientProvider])

  // FIXME(tracing): have context propagators provided by the runtime
  private val otelTraceHeaders: Vector[HttpHeader] = {
    val builder = Vector.newBuilder[HttpHeader]
    telemetryContext.foreach(context =>
      W3CTraceContextPropagator
        .getInstance()
        .inject(
          context,
          null,
          // Note: side-effecting instead of mutable collection
          (_: scala.Any, key: String, value: String) => {
            builder += RawHeader.create(key, value)
          }))
    builder.result()
  }

  private def isServiceName(name: String): Boolean =
    !name.contains('.') && !name.contains(':') && name != "localhost"

  override def httpClientFor(name: String): HttpClient = {
    if (platformService.isDefined && !isServiceName(name))
      throw new IllegalArgumentException(
        s"A provider for platform service [${platformService.get}] only accepts a bare service name, got [$name]")
    httpMockLookup(name) match {
      case Some(handler) => new MockHttpClientImpl(system, name, handler, sdkExecutor)
      case None          => realHttpClientFor(name)
    }
  }

  override def httpClientForServer(serverName: String): HttpClient = {
    if (platformService.isDefined)
      throw new IllegalArgumentException(
        s"A provider for platform service [${platformService.get}] only accepts a bare service name, " +
        s"not the HTTP server [$serverName] of the configuration")
    httpMockLookup(serverName) match {
      case Some(handler) =>
        // The mock makes its URL from the name. A server name does not have to be a host name.
        val host =
          if (Try(Uri.create("http://" + serverName).getHost.address()).toOption.contains(serverName)) serverName
          else "mocked-http-server"
        new MockHttpClientImpl(system, host, handler, sdkExecutor)
      case None =>
        val server = servers.settings.getOrElse(
          serverName,
          throw new IllegalArgumentException(
            s"No HTTP server [$serverName] is defined in [akka.javasdk.http-client.servers]"))
        // The runtime produces the credentials for each request. They only go to the server of the configuration.
        val credentials =
          if (server.auth == SpiRemoteClientAuth.NoAuth) None
          else
            Some(() => servers.credentials.headers(serverName).map(_.map(h => h: HttpHeader))(system.executionContext))
        val namedServer = new HttpClientImpl.NamedServer(
          serverName,
          Uri.create(server.url),
          credentials,
          headers =>
            servers.credentials.rejected(serverName, headers.map(_.asInstanceOf[akka.http.scaladsl.model.HttpHeader])))
        new HttpClientImpl(system, server.url, otelTraceHeaders, None, sdkExecutor, None, Some(namedServer))
    }
  }

  private def realHttpClientFor(name: String): HttpClient = {
    val nameIsService = isServiceName(name)
    val (baseUrl, connectionPoolSettings) =
      if (nameIsService) {
        settings.devModeSettings match {
          case Some(devModeSettings) =>
            // Note: platform services do not exist in dev mode, a service that belongs to one is looked up by name only
            devModeSettings.backoffice.services.get(name) match {
              case Some(_) if platformService.isDefined =>
                throw new IllegalArgumentException(
                  s"Service [$name] in platform service [${platformService.get}] cannot be reached through a backoffice mapping in dev mode")
              case Some(backofficeSettings) =>
                (s"https://${backofficeSettings.backofficeProxyHost}", None)
              case None =>
                val devModeResolverTransport = ClientTransport.withCustomResolver((name, port) =>
                  // dev mode, other service name, use Akka discovery to find it
                  // the runtime has set up a mechanism that finds locally running
                  // services. Since in dev mode blocking is probably fine for now.
                  Discovery(system.classicSystem).discovery
                    .lookup(name, 5.seconds)
                    .map { resolved =>
                      try {
                        val resolvedTarget = resolved.addresses.head
                        log.debug(
                          "Local service resolution found service [{}] at [{}:{}]",
                          name,
                          resolvedTarget.host,
                          port)
                        InetSocketAddress.createUnresolved(resolvedTarget.host, resolvedTarget.port.getOrElse(port))
                      } catch {
                        case NonFatal(ex) =>
                          throw new RuntimeException(
                            s"Failed to look up service [$name] in dev-mode, make sure that it is also running " +
                            "with a separate port and service name correctly defined in its application.conf under 'akka.javasdk.dev-mode.service-name' " +
                            "if it differs from the maven project name.",
                            ex)
                      }
                    }(system.executionContext))

                val connectionSettings = ClientConnectionSettings(system).withTransport(devModeResolverTransport)
                val poolSettings = ConnectionPoolSettings(system).withConnectionSettings(connectionSettings)

                (
                  // always http because local
                  s"http://$name",
                  Some(poolSettings))
            }
          case None =>
            // production, request to other service, service mesh manages TLS
            (s"http://${ServiceAddress.hostFor(name, deploymentInfo, platformService)}", None)
        }
      } else {
        // if it isn't a service, we expect it is arbitrary http or https server including the protocol part
        if (!name.startsWith("http://") && !name.startsWith("https://"))
          throw new IllegalArgumentException(
            s"httpClientFor accepts an akka service name or an arbitrary http server prefixed by http:// or https://, got [$name]")
        (name, None)
      }

    // FIXME fail fast on too large request
    // .filter(ExchangeFilterFunctions.limitResponseSize(MaxCrossServiceResponseContentLength))

    val defaultHeaders =
      if (nameIsService)
        // cross service request, include auth and caller identity
        // a platform service ignores the caller identity of a parent project caller, so it is left off
        otelTraceHeaders ++ remoteIdentificationHeader ++ callerSpiffeHeader.filter(_ => platformService.isEmpty)
      else
        // arbitrary http request
        otelTraceHeaders

    val headerProvider = for {
      devModeSettings <- settings.devModeSettings if nameIsService
      settings <- devModeSettings.backoffice.services.get(name)
    } yield () => {
      BackofficeAccessTokenCache(system)
        .accessToken()
        .map { token =>
          val host = s"${settings.serviceName}.${settings.projectId}.svc.kalix.local"
          Seq(RawHeader.create("kalix-proxy-host", host), RawHeader.create("kalix-proxy-authorization", token))
        }(system.executionContext)
    }

    new HttpClientImpl(system, baseUrl, defaultHeaders, headerProvider, sdkExecutor, connectionPoolSettings)
  }

  def withTelemetryContext(telemetryContext: OtelContext): HttpClientProvider =
    new HttpClientProviderImpl(
      system,
      Some(telemetryContext),
      remoteIdentificationHeader,
      settings,
      deploymentInfo,
      sdkExecutor,
      connectionPoolSettings,
      httpMockLookup,
      callerSpiffeHeader,
      platformService,
      servers)

  def withCallerSpiffeHeader(headerValue: String): HttpClientProviderImpl =
    new HttpClientProviderImpl(
      system,
      telemetryContext,
      remoteIdentificationHeader,
      settings,
      deploymentInfo,
      sdkExecutor,
      connectionPoolSettings,
      httpMockLookup,
      Some(RawHeader.create(SpiSpiffeContext.CallerSpiffeHeaderName, headerValue)),
      platformService,
      servers)

  override def forPlatformService(platformService: String): HttpClientProvider =
    new HttpClientProviderImpl(
      system,
      telemetryContext,
      remoteIdentificationHeader,
      settings,
      deploymentInfo,
      sdkExecutor,
      connectionPoolSettings,
      httpMockLookup,
      callerSpiffeHeader,
      ServiceAddress.scopeFor(platformService, deploymentInfo),
      servers)

}

/**
 * INTERNAL API
 */
@InternalApi
private[akka] object HttpClientProviderImpl {

  /** The HTTP servers of the configuration, and the credentials that the runtime produces for them. */
  final class Servers(val settings: Map[String, SpiHttpClientSettings], val credentials: SpiRemoteClientCredentials)

  object Servers {
    val Empty: Servers = new Servers(
      Map.empty,
      (serverName: String) => Future.failed(new IllegalArgumentException(s"No HTTP server [$serverName] is defined")))
  }
}
