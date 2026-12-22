/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.grpc

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._
import scala.util.Failure
import scala.util.Success
import scala.util.control.NonFatal

import akka.Done
import akka.actor.ClassicActorSystemProvider
import akka.actor.CoordinatedShutdown
import akka.actor.typed.ActorSystem
import akka.annotation.InternalApi
import akka.grpc.GrpcClientSettings
import akka.grpc.javadsl.AkkaGrpcClient
import akka.http.scaladsl.model.HttpHeader
import akka.javasdk.grpc.GrpcClientProvider
import akka.javasdk.impl.ErrorHandling.unwrapInvocationTargetExceptionCatcher
import akka.javasdk.impl.ServiceAddress
import akka.javasdk.impl.Settings
import akka.javasdk.impl.backoffice.BackofficeAccessTokenCache
import akka.javasdk.impl.grpc.GrpcClientProviderImpl.AuthHeaders
import akka.runtime.sdk.spi.DeploymentInfo
import akka.runtime.sdk.spi.SpiBackofficeServiceSettings
import akka.runtime.sdk.spi.SpiGrpcClientSettings
import akka.runtime.sdk.spi.SpiRemoteClientAuth
import akka.runtime.sdk.spi.SpiRemoteClientCredentials
import akka.runtime.sdk.spi.SpiSpiffeContext
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigUtil
import io.grpc.CallCredentials
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ForwardingClientCall
import io.grpc.ForwardingClientCallListener
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.SecurityLevel
import io.grpc.Status
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.{ Context => OtelContext }
import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 */
@InternalApi
private[akka] object GrpcClientProviderImpl {
  final case class AuthHeaders(headerName: String, headerValue: String)
  final case class ClientKey(
      clientClass: Class[_],
      serviceName: String,
      platformService: Option[String] = None,
      // a server of the configuration, which can have the name of a service
      namedServer: Boolean = false)

  private def isAkkaService(serviceName: String): Boolean = !(serviceName.contains('.') || serviceName.contains(':'))

  /**
   * Picks up the service specific config from the client config block, sanitizes to allowed config and makes sure the
   * return will always be at least an empty block entry with the service name (needed for Akka gRPC).
   *
   * @param clientConfig
   *   the config under `akka.javasdk.grpc.client`
   */
  private[grpc] def serviceConfigFor(serviceName: String, clientConfig: Config): Config = {
    val quotedServiceName = s""""$serviceName""""
    // defaults but there must be an entry or akka grpc config parsing fails
    def emptyServiceConfig = ConfigFactory.parseString(s"""$quotedServiceName = {}""")

    // external service, details defined in user config,
    if (clientConfig.hasPath(quotedServiceName)) {
      // we do not allow any Akka gRPC setting, but a limited subset
      val sanitized = onlyAllowedAkkaGrpcSettings(clientConfig.getConfig(quotedServiceName))
      if (sanitized.isEmpty) emptyServiceConfig
      else sanitized.atPath(quotedServiceName)
    } else {
      emptyServiceConfig
    }
  }

  private val allowedAkkaGrpClientSettings = Set("host", "port", "use-tls")

  private def onlyAllowedAkkaGrpcSettings(config: Config): Config = {
    var safeConfig = ConfigFactory.empty()
    allowedAkkaGrpClientSettings.foreach(key =>
      if (config.hasPath(key))
        safeConfig = safeConfig.withValue(key, config.getValue(key)))
    safeConfig
  }

  /** The gRPC servers of the configuration, and the credentials that the runtime produces for them. */
  final class Servers(val settings: Map[String, SpiGrpcClientSettings], val credentials: SpiRemoteClientCredentials)

  object Servers {
    val Empty: Servers = new Servers(
      Map.empty,
      new SpiRemoteClientCredentials {
        override def headers(serverName: String): Future[Seq[HttpHeader]] =
          Future.failed(new IllegalArgumentException(s"No configuration for remote HTTP server [$serverName]"))
      })
  }

  // The headers of the credentials that a call sent, for the report of a call that the server did not accept.
  private[grpc] val SentCredentials: CallOptions.Key[AtomicReference[Seq[HttpHeader]]] =
    CallOptions.Key.create("akka-javasdk-sent-credentials")

  /**
   * Adds the credentials of a gRPC server of the configuration to each call. The runtime produces them for each call,
   * since a token can change. They only go over a connection with TLS.
   */
  private[grpc] final class ServerCallCredentials(serverName: String, credentials: SpiRemoteClientCredentials)(implicit
      ec: ExecutionContext)
      extends CallCredentials {
    override def applyRequestMetadata(
        requestInfo: CallCredentials.RequestInfo,
        appExecutor: Executor,
        applier: CallCredentials.MetadataApplier): Unit =
      if (requestInfo.getSecurityLevel != SecurityLevel.PRIVACY_AND_INTEGRITY)
        applier.fail(
          Status.UNAUTHENTICATED.withDescription(
            s"The credentials of gRPC server [$serverName] only go over TLS, and the connection has no TLS"))
      else
        credentials.grpcHeaders(serverName).onComplete {
          case Success(sent) =>
            val metadata = new Metadata()
            sent.foreach(header =>
              metadata.put(Metadata.Key.of(header.lowercaseName(), Metadata.ASCII_STRING_MARSHALLER), header.value()))
            Option(requestInfo.getCallOptions.getOption(SentCredentials)).foreach(_.set(sent))
            applier(metadata)
          case Failure(e) =>
            // The message of the failure can hold details of the deployment, so it is only the cause.
            applier.fail(
              Status.UNAUTHENTICATED
                .withDescription(s"The credentials of gRPC server [$serverName] are not available")
                .withCause(e))
        }
  }

  /**
   * Reports a call that the server answered with `UNAUTHENTICATED` to the runtime, which then drops the token of the
   * call when it can get another one. The call itself fails.
   */
  private[grpc] final class RejectedCredentialsInterceptor(serverName: String, credentials: SpiRemoteClientCredentials)
      extends ClientInterceptor {
    override def interceptCall[ReqT, RespT](
        method: MethodDescriptor[ReqT, RespT],
        callOptions: CallOptions,
        next: Channel): ClientCall[ReqT, RespT] = {
      val sent = new AtomicReference[Seq[HttpHeader]](Nil)
      new ForwardingClientCall.SimpleForwardingClientCall[ReqT, RespT](
        next.newCall(method, callOptions.withOption(SentCredentials, sent))) {
        override def start(responseListener: ClientCall.Listener[RespT], headers: Metadata): Unit =
          super.start(
            new ForwardingClientCallListener.SimpleForwardingClientCallListener[RespT](responseListener) {
              override def onClose(status: Status, trailers: Metadata): Unit = {
                val headersOfCall = sent.get()
                if (status.getCode == Status.Code.UNAUTHENTICATED && headersOfCall.nonEmpty)
                  try credentials.grpcRejected(serverName, headersOfCall)
                  catch { case NonFatal(_) => }
                super.onClose(status, trailers)
              }
            },
            headers)
      }
    }
  }

  private val KalixProxyHost = Metadata.Key.of("kalix-proxy-host", Metadata.ASCII_STRING_MARSHALLER)
  private val KalixProxyAuthorization = Metadata.Key.of("kalix-proxy-authorization", Metadata.ASCII_STRING_MARSHALLER)
}

/**
 * INTERNAL API
 */
@InternalApi
private[akka] final class GrpcClientProviderImpl(
    system: ActorSystem[_],
    settings: Settings,
    userServiceConfig: Config,
    deploymentInfo: DeploymentInfo,
    remoteIdentificationHeader: Option[AuthHeaders],
    // Only populated by the testkit; production and dev-mode runners use the default no-op lookup.
    grpcMockLookup: GrpcClientProviderImpl.ClientKey => Option[AkkaGrpcClient] = _ => None,
    servers: GrpcClientProviderImpl.Servers = GrpcClientProviderImpl.Servers.Empty)
    extends GrpcClientProvider {
  import GrpcClientProviderImpl._
  import system.executionContext

  private val log = LoggerFactory.getLogger(classOf[GrpcClientProvider])

  private val clients = new ConcurrentHashMap[ClientKey, AkkaGrpcClient]()

  // A var because of overrideClientConfigFor, which is the only thing that ever replaces it.
  @volatile private var clientConfig = userServiceConfig.getConfig("akka.javasdk.grpc.client")

  /**
   * INTERNAL API: Override the host, port and use-tls of the `akka.javasdk.grpc.client` entry for one service.
   *
   * For the testkit, which points a client back at the service under test but only learns the port once the runtime has
   * bound it. Clients are created lazily, so an entry set before the first lookup for that service is the one used.
   */
  @InternalApi
  private[akka] def overrideClientConfigFor(serviceName: String, host: String, port: Int, useTls: Boolean): Unit = {
    val quotedServiceName = ConfigUtil.quoteString(serviceName)
    val quotedHost = ConfigUtil.quoteString(host)
    val entry = ConfigFactory.parseString(s"""
        $quotedServiceName {
          host = $quotedHost
          port = $port
          use-tls = $useTls
        }
        """)
    clientConfig = entry.withFallback(clientConfig)
  }

  CoordinatedShutdown(system).addTask(CoordinatedShutdown.PhaseServiceStop, "stop-grpc-clients")(() =>
    Future
      .traverse(clients.values().asScala)(_.close().asScala)
      .map(_ => Done))

  override def grpcClientFor[T <: AkkaGrpcClient](serviceClass: Class[T], serviceName: String): T =
    grpcClientFor(
      serviceClass,
      serviceName,
      platformService = None,
      traceHeaders = Vector.empty,
      callerSpiffeHeader = None)

  override def grpcClientForServer[T <: AkkaGrpcClient](serviceClass: Class[T], serverName: String): T =
    grpcClientForServer(serviceClass, serverName, traceHeaders = Vector.empty)

  override def forPlatformService(platformService: String): GrpcClientProvider =
    new ScopedProvider(ServiceAddress.scopeFor(platformService, deploymentInfo), Vector.empty, None)

  /**
   * The provider handed to user code when scoped to a platform service, or carrying headers for the current call, or
   * both. Clients come from the shared cache of the enclosing provider, so that a scoped provider per component
   * instance or request does not create and cache a new client.
   */
  private final class ScopedProvider(
      platformService: Option[String],
      traceHeaders: Vector[(String, String)],
      callerSpiffeHeader: Option[String])
      extends GrpcClientProvider {

    override def grpcClientFor[T <: AkkaGrpcClient](serviceClass: Class[T], serviceName: String): T =
      GrpcClientProviderImpl.this.grpcClientFor(
        serviceClass,
        serviceName,
        platformService,
        traceHeaders,
        callerSpiffeHeader)

    override def grpcClientForServer[T <: AkkaGrpcClient](serviceClass: Class[T], serverName: String): T = {
      if (platformService.isDefined)
        throw new IllegalArgumentException(
          s"A provider for platform service [${platformService.get}] only accepts a bare service name, " +
          s"not the gRPC server [$serverName] of the configuration")
      GrpcClientProviderImpl.this.grpcClientForServer(serviceClass, serverName, traceHeaders)
    }

    override def forPlatformService(platformService: String): GrpcClientProvider =
      new ScopedProvider(ServiceAddress.scopeFor(platformService, deploymentInfo), traceHeaders, callerSpiffeHeader)
  }

  // The caller's SPIFFE identity never goes to a server of the configuration.
  private def grpcClientForServer[T <: AkkaGrpcClient](
      serviceClass: Class[T],
      serverName: String,
      traceHeaders: Vector[(String, String)]): T =
    // a mock of the testkit for the name is used without credentials
    grpcMockLookup(ClientKey(serviceClass, serverName)) match {
      case Some(mock) => mock.asInstanceOf[T]
      case None =>
        val server = servers.settings.getOrElse(
          serverName,
          throw new IllegalArgumentException(
            s"No gRPC server [$serverName] is defined in [akka.javasdk.grpc-client.servers]"))
        val clientKey = ClientKey(serviceClass, serverName, namedServer = true)
        val client = clients
          .computeIfAbsent(
            clientKey,
            { _ =>
              val client = createClient(serviceClass, serverClientSettings(serverName, server))
              client.closed().asScala.foreach(_ => clients.remove(clientKey, client))
              client
            })
          .asInstanceOf[T]
        traceHeaders.foldLeft(client) { case (acc, (key, value)) =>
          acc.addRequestHeader(key, value).asInstanceOf[T]
        }
    }

  private[grpc] def serverClientSettings(serverName: String, server: SpiGrpcClientSettings): GrpcClientSettings = {
    log.debug("Creating gRPC client for server [{}] of the configuration", serverName)
    val settings = GrpcClientSettings.connectToServiceAt(server.host, server.port)(system).withTls(server.useTls)
    // The runtime produces the credentials for each call. The channel only goes to the server of the configuration.
    if (server.auth == SpiRemoteClientAuth.NoAuth) settings
    else
      settings
        .withCallCredentials(new ServerCallCredentials(serverName, servers.credentials))
        .withChannelBuilderOverrides(_.intercept(new RejectedCredentialsInterceptor(serverName, servers.credentials)))
  }

  private def grpcClientFor[T <: AkkaGrpcClient](
      serviceClass: Class[T],
      serviceName: String,
      platformService: Option[String],
      traceHeaders: Vector[(String, String)],
      callerSpiffeHeader: Option[String]): T = {
    if (platformService.isDefined && !isAkkaService(serviceName))
      throw new IllegalArgumentException(
        s"A provider for platform service [${platformService.get}] only accepts a bare service name, got [$serviceName]")
    // mocks are registered by service name only, and also apply to a service that belongs to a platform service
    grpcMockLookup(ClientKey(serviceClass, serviceName)) match {
      case Some(mock) =>
        // Skip header propagation for mocked clients — user-provided mock subclasses don't
        // typically implement addRequestHeader and would throw or return a non-mock instance.
        mock.asInstanceOf[T]
      case None =>
        val clientKey = ClientKey(serviceClass, serviceName, platformService)
        val client = clients
          .computeIfAbsent(
            clientKey,
            { _ =>
              val client = createNewClientFor(serviceClass, serviceName, platformService)
              client.closed().asScala.foreach { _ =>
                // user should not close client, but just to be sure we don't keep it around if they do
                clients.remove(clientKey, client)
              }
              client
            })
          .asInstanceOf[T]
        // the caller's SPIFFE identity goes on cross-service (Akka) calls, never on external ones,
        // and not to a platform service, which ignores it for a parent project caller
        val headers =
          if (isAkkaService(serviceName) && platformService.isEmpty)
            traceHeaders ++ callerSpiffeHeader.map(SpiSpiffeContext.CallerSpiffeHeaderName -> _)
          else traceHeaders
        headers.foldLeft(client) { case (acc, (key, value)) =>
          acc.addRequestHeader(key, value).asInstanceOf[T]
        }
    }
  }

  private[akka] def createNewClientFor[T <: AkkaGrpcClient](
      clientClass: Class[T],
      serviceName: String,
      platformService: Option[String] = None): T = {
    val clientSettings = {
      if (isAkkaService(serviceName)) {
        // special cases in dev mode:
        settings.devModeSettings match {
          case Some(devModeSettings) =>
            // Note: platform services do not exist in dev mode, a service that belongs to one is looked up by name only
            // First check for dev backoffice config
            devModeSettings.backoffice.services.get(serviceName) match {
              case Some(_) if platformService.isDefined =>
                throw new IllegalArgumentException(
                  s"Service [$serviceName] in platform service [${platformService.get}] cannot be reached through a backoffice mapping in dev mode")
              case Some(backofficeServiceSettings) =>
                clientSettingsFromBackofficeSettings(backofficeServiceSettings)

              // Allow config to override services to talk to services running wherever (auth headers won't work though)
              case None if clientConfig.hasPath(serviceName) =>
                log.info("Using explicit dev mode config gRPC client override for service [{}]", serviceName)
                clientSettingsFromConfig(serviceName)
              case _ =>
                // Normally: local service discovery when running locally and trying to use gRPC
                localDevModeDiscovery(serviceName)
            }

          case None =>
            // in production, we rely on DNS and service mesh transports, no overrides allowed
            if (clientConfig.hasPath(serviceName)) {
              log.warn(
                s"Configuration override for [${serviceName}] found in 'application.conf'. This is not supported and is ignored.")
            }

            log.debug("Creating gRPC client for Akka service [{}], platform service [{}]", serviceName, platformService)
            GrpcClientSettings
              .connectToServiceAt(ServiceAddress.hostFor(serviceName, deploymentInfo, platformService), 80)(system)
              // (TLS is handled for us by Kalix infra)
              .withTls(false)
        }
      } else {
        // external/public gRPC service
        log.debug("Creating gRPC client for external service [{}]", serviceName)
        if (clientConfig.hasPath(s""""${serviceName}"""")) {
          // user provided config for fqdn of service
          clientSettingsFromConfig(serviceName)
        } else {
          // or no config, we expect it is HTTPS on default port
          log.debug("Creating gRPC client for external service [{}] port [443]", serviceName)
          GrpcClientSettings.connectToServiceAt(serviceName, 443)(system)
        }
      }
    }

    createClient(clientClass, clientSettings)
  }

  private def createClient[T <: AkkaGrpcClient](clientClass: Class[T], clientSettings: GrpcClientSettings): T =
    // Java API - static create
    try {
      val create =
        clientClass.getMethod("create", classOf[GrpcClientSettings], classOf[ClassicActorSystemProvider])
      val client = create.invoke(null, clientSettings, system).asInstanceOf[AkkaGrpcClient]
      client.asInstanceOf[T]
    } catch unwrapInvocationTargetExceptionCatcher

  private def clientSettingsFromConfig(serviceName: String): GrpcClientSettings = {
    val serviceConfig = serviceConfigFor(serviceName, clientConfig)
    GrpcClientSettings.fromConfig(serviceName, serviceConfig)(system)
  }

  private def clientSettingsFromBackofficeSettings(settings: SpiBackofficeServiceSettings): GrpcClientSettings = {
    val accessTokenCache = BackofficeAccessTokenCache(system)
    GrpcClientSettings
      .connectToServiceAt(settings.backofficeProxyHost, 443)(system)
      .withCallCredentials(new CallCredentials {
        override def applyRequestMetadata(
            requestInfo: CallCredentials.RequestInfo,
            appExecutor: Executor,
            applier: CallCredentials.MetadataApplier): Unit = {
          accessTokenCache.accessToken().onComplete {
            case Success(accessToken) =>
              val headers = new Metadata()
              val host = s"${settings.serviceName}.${settings.projectId}.svc.kalix.local"
              headers.put(KalixProxyHost, host)
              headers.put(KalixProxyAuthorization, accessToken)
              applier(headers)
            case Failure(exception) =>
              applier.fail(Status.INTERNAL.withCause(exception))
          }
        }
      })
  }

  private def localDevModeDiscovery(serviceName: String): GrpcClientSettings = {
    try {
      // The runtime has set up an Akka discovery mechanism that finds locally running
      // services. Since in dev mode only blocking is fine for now.
      log.debug("Creating dev mode gRPC client for Akka service [{}] using local discovery", serviceName)
      val settings = GrpcClientSettings
        .usingServiceDiscovery(serviceName)(system)
        // (No TLS locally)
        .withTls(false)

      remoteIdentificationHeader match {
        case Some(auth) =>
          val headers = new Metadata()
          headers.put(Metadata.Key.of(auth.headerName, Metadata.ASCII_STRING_MARSHALLER), auth.headerValue)
          settings.withCallCredentials(new CallCredentials {
            override def applyRequestMetadata(
                requestInfo: CallCredentials.RequestInfo,
                appExecutor: Executor,
                applier: CallCredentials.MetadataApplier): Unit = {
              applier.apply(headers)
            }
          })
        case None => settings
      }
    } catch {
      case NonFatal(ex) =>
        throw new RuntimeException(
          s"Failed to look up service [${serviceName}] in dev-mode, make sure that it is also running " +
          "with a separate port and service name correctly defined in its application.conf under 'akka.javasdk.dev-mode.service-name' " +
          "if it differs from the maven project name",
          ex)
    }
  }

  // FIXME(tracing): have context propagators provided by the runtime
  def withCallContext(telemetryContext: Option[OtelContext], callerSpiffeHeader: Option[String]): GrpcClientProvider = {
    val otelTraceHeaders: Vector[(String, String)] = {
      val builder = Vector.newBuilder[(String, String)]
      telemetryContext.foreach(context =>
        W3CTraceContextPropagator
          .getInstance()
          .inject(
            context,
            null,
            // Note: side-effecting instead of mutable collection
            (_: scala.Any, key: String, value: String) => {
              builder += ((key, value))
            }))
      builder.result()
    }
    if (otelTraceHeaders.isEmpty && callerSpiffeHeader.isEmpty) this
    else new ScopedProvider(platformService = None, otelTraceHeaders, callerSpiffeHeader)
  }
}
