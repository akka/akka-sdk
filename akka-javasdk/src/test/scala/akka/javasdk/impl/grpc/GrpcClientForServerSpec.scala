/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.grpc

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.TrustManagerFactory

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

import akka.actor.testkit.typed.scaladsl.LogCapturing
import akka.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import akka.grpc.javadsl.AkkaGrpcClient
import akka.http.scaladsl.model.HttpHeader
import akka.http.scaladsl.model.headers.RawHeader
import akka.javasdk.impl.Settings
import akka.runtime.sdk.spi.DeploymentInfo
import akka.runtime.sdk.spi.SpiGrpcClientSettings
import akka.runtime.sdk.spi.SpiRemoteClientAuth
import akka.runtime.sdk.spi.SpiRemoteClientCredentials
import akka.runtime.sdk.spi.SpiSpiffeContext
import com.typesafe.config.ConfigFactory
import io.grpc.Attributes
import io.grpc.CallCredentials
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.HandlerRegistry
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.SecurityLevel
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerMethodDefinition
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder
import io.grpc.stub.ClientCalls
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.context.{ Context => OtelContext }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class GrpcClientForServerSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers with LogCapturing {

  // The runtime side: a new token for each call, and a record of what was asked for and reported.
  private final class Credentials(available: Boolean = true) extends SpiRemoteClientCredentials {
    val calls = new ConcurrentLinkedQueue[String]()
    val rejections = new ConcurrentLinkedQueue[(String, Seq[String])]()
    private val produced = new AtomicInteger(0)
    override def headers(serverName: String): Future[Seq[HttpHeader]] =
      Future.failed(new IllegalStateException("the credentials of an HTTP server are not for a gRPC server"))
    override def grpcHeaders(serverName: String): Future[Seq[HttpHeader]] = {
      calls.add(serverName)
      if (available) Future.successful(Seq(RawHeader("Authorization", s"Bearer token-${produced.incrementAndGet()}")))
      else Future.failed(new RuntimeException("DEPLOYMENT-DETAIL"))
    }
    override def grpcRejected(serverName: String, headers: Seq[HttpHeader]): Boolean = {
      rejections.add((serverName, headers.map(_.value())))
      true
    }
  }

  private def provider(
      credentials: Credentials,
      mocks: Map[GrpcClientProviderImpl.ClientKey, AkkaGrpcClient] = Map.empty) =
    new GrpcClientProviderImpl(
      system,
      Settings(devModeSettings = None),
      ConfigFactory.parseString("akka.javasdk.grpc.client {}"),
      new DeploymentInfo("abc", "abc", None),
      None,
      mocks.get,
      new GrpcClientProviderImpl.Servers(
        Map(
          "claims" -> new SpiGrpcClientSettings("grpc.example.com", 8443, true, SpiRemoteClientAuth.WorkloadIdentity),
          "open" -> new SpiGrpcClientSettings("open.example.com", 9000, false, SpiRemoteClientAuth.NoAuth)),
        credentials))

  private val client = classOf[FakeGrpcClient]

  private def requestInfo(security: SecurityLevel, options: CallOptions = CallOptions.DEFAULT) =
    new CallCredentials.RequestInfo {
      override def getMethodDescriptor: MethodDescriptor[_, _] = null
      override def getCallOptions: CallOptions = options
      override def getSecurityLevel: SecurityLevel = security
      override def getAuthority: String = "grpc.example.com"
      override def getTransportAttrs: Attributes = Attributes.EMPTY
    }

  // The outcome of the credentials for one call: the headers, or the status of the failure.
  private final class Applier extends CallCredentials.MetadataApplier {
    val outcome = new AtomicReference[Either[Status, Metadata]]()
    override def apply(headers: Metadata): Unit = outcome.set(Right(headers))
    override def fail(status: Status): Unit = outcome.set(Left(status))
  }

  private val directExecutor: Executor = _.run()

  private def applied(callCredentials: CallCredentials, info: CallCredentials.RequestInfo): Either[Status, Metadata] = {
    val applier = new Applier
    callCredentials.applyRequestMetadata(info, directExecutor, applier)
    eventually(applier.outcome.get() should not be null)
    applier.outcome.get()
  }

  private val authorization = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)

  "The gRPC client of a server of the configuration" should {

    "connect to the host and the port of the configuration" in {
      val credentials = new Credentials
      val claims = provider(credentials).grpcClientForServer(client, "claims").settings
      claims.serviceName shouldBe "grpc.example.com"
      claims.defaultPort shouldBe 8443
      claims.useTls shouldBe true
      claims.callCredentials should not be empty

      val open = provider(credentials).grpcClientForServer(client, "open").settings
      open.serviceName shouldBe "open.example.com"
      open.useTls shouldBe false
      // no credentials for a server without auth
      open.callCredentials shouldBe empty
    }

    "add the credentials that the runtime produces, for each call" in {
      val credentials = new Credentials
      val callCredentials = provider(credentials).grpcClientForServer(client, "claims").settings.callCredentials.get

      val first = applied(callCredentials, requestInfo(SecurityLevel.PRIVACY_AND_INTEGRITY))
      val second = applied(callCredentials, requestInfo(SecurityLevel.PRIVACY_AND_INTEGRITY))

      first.map(_.get(authorization)) shouldBe Right("Bearer token-1")
      second.map(_.get(authorization)) shouldBe Right("Bearer token-2")
      credentials.calls.asScala.toSeq shouldBe Seq("claims", "claims")
    }

    "not ask for the credentials, and fail the call, for a connection without TLS" in {
      val credentials = new Credentials
      val callCredentials = provider(credentials).grpcClientForServer(client, "claims").settings.callCredentials.get

      Seq(SecurityLevel.NONE, SecurityLevel.INTEGRITY).foreach { level =>
        val status = applied(callCredentials, requestInfo(level)).swap.getOrElse(fail("the call got credentials"))
        status.getCode shouldBe Status.Code.UNAUTHENTICATED
        status.getDescription should include("[claims]")
      }
      credentials.calls.asScala shouldBe empty
    }

    "fail the call with a status that names the server when the runtime has no credentials" in {
      val callCredentials =
        provider(new Credentials(available = false)).grpcClientForServer(client, "claims").settings.callCredentials.get

      val status = applied(callCredentials, requestInfo(SecurityLevel.PRIVACY_AND_INTEGRITY)).swap
        .getOrElse(fail("the call got credentials"))
      status.getCode shouldBe Status.Code.UNAUTHENTICATED
      status.getDescription shouldBe "The credentials of gRPC server [claims] are not available"
      (status.getDescription should not).include("DEPLOYMENT-DETAIL")
    }

    "report a call that the server answered with UNAUTHENTICATED, with the credentials of that call" in {
      val credentials = new Credentials
      val callCredentials =
        new GrpcClientProviderImpl.ServerCallCredentials("claims", credentials)(system.executionContext)
      val interceptor = new GrpcClientProviderImpl.RejectedCredentialsInterceptor("claims", credentials)

      // the transport side of a call: it applies the credentials with the options of the call, then closes it
      def call(status: Status): Unit = {
        val channel = new Channel {
          override def authority(): String = "grpc.example.com"
          override def newCall[ReqT, RespT](
              method: MethodDescriptor[ReqT, RespT],
              options: CallOptions): ClientCall[ReqT, RespT] =
            new ClientCall[ReqT, RespT] {
              override def start(listener: ClientCall.Listener[RespT], headers: Metadata): Unit = {
                applied(callCredentials, requestInfo(SecurityLevel.PRIVACY_AND_INTEGRITY, options))
                listener.onClose(status, new Metadata())
              }
              override def request(numMessages: Int): Unit = ()
              override def cancel(message: String, cause: Throwable): Unit = ()
              override def halfClose(): Unit = ()
              override def sendMessage(message: ReqT): Unit = ()
            }
        }
        interceptor
          .interceptCall[String, String](null, CallOptions.DEFAULT, channel)
          .start(new ClientCall.Listener[String] {}, new Metadata())
      }

      call(Status.OK)
      call(Status.PERMISSION_DENIED)
      credentials.rejections.asScala shouldBe empty

      call(Status.UNAUTHENTICATED)
      credentials.rejections.asScala.toSeq shouldBe Seq("claims" -> Seq("Bearer token-3"))
    }

    "report an UNAUTHENTICATED answer of a server over TLS, with the settings of the client" in {
      // a key and a certificate for localhost, made for this test
      val keyStoreFile = Files.createTempFile("grpc-client-for-server-spec", ".p12")
      Files.delete(keyStoreFile)
      val keytool = new ProcessBuilder(
        java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "keytool").toString,
        "-genkeypair",
        "-alias",
        "server",
        "-keyalg",
        "RSA",
        "-keysize",
        "2048",
        "-validity",
        "2",
        "-dname",
        "CN=localhost",
        "-ext",
        "san=dns:localhost",
        "-storetype",
        "PKCS12",
        "-keystore",
        keyStoreFile.toString,
        "-storepass",
        "changeit").inheritIO().start()
      keytool.waitFor() shouldBe 0
      val keyStore = KeyStore.getInstance("PKCS12")
      val in = Files.newInputStream(keyStoreFile)
      try keyStore.load(in, "changeit".toCharArray)
      finally {
        in.close()
        Files.delete(keyStoreFile)
      }
      val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
      keyManagers.init(keyStore, "changeit".toCharArray)
      val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
      trustManagers.init(keyStore)

      val bytes = new MethodDescriptor.Marshaller[Array[Byte]] {
        override def stream(value: Array[Byte]): InputStream = new ByteArrayInputStream(value)
        override def parse(stream: InputStream): Array[Byte] = stream.readAllBytes()
      }
      val method = MethodDescriptor
        .newBuilder(bytes, bytes)
        .setType(MethodDescriptor.MethodType.UNARY)
        .setFullMethodName("test.Claims/Lookup")
        .build()
      // a server that does not accept the credentials of any call
      val received = new ConcurrentLinkedQueue[String]()
      val server = NettyServerBuilder
        .forPort(0)
        .sslContext(GrpcSslContexts.configure(SslContextBuilder.forServer(keyManagers)).build())
        .fallbackHandlerRegistry(new HandlerRegistry {
          override def lookupMethod(methodName: String, authority: String): ServerMethodDefinition[_, _] =
            ServerMethodDefinition.create(
              method,
              new ServerCallHandler[Array[Byte], Array[Byte]] {
                override def startCall(call: ServerCall[Array[Byte], Array[Byte]], headers: Metadata)
                    : ServerCall.Listener[Array[Byte]] = {
                  received.add(String.valueOf(headers.get(authorization)))
                  call.close(Status.UNAUTHENTICATED, new Metadata())
                  new ServerCall.Listener[Array[Byte]] {}
                }
              })
        })
        .build()
        .start()

      val credentials = new Credentials
      val settings = provider(credentials).grpcClientForServer(client, "claims").settings
      // the channel and the call options as the client makes them from its settings, with the test server in place
      val channel = settings
        .channelBuilderOverrides(NettyChannelBuilder.forAddress("localhost", server.getPort))
        .sslContext(GrpcSslContexts.forClient().trustManager(trustManagers).build())
        .build()
      try {
        val failure = intercept[StatusRuntimeException](
          ClientCalls.blockingUnaryCall(
            channel,
            method,
            CallOptions.DEFAULT.withCallCredentials(settings.callCredentials.get),
            Array.emptyByteArray))
        failure.getStatus.getCode shouldBe Status.Code.UNAUTHENTICATED
        received.asScala.toSeq shouldBe Seq("Bearer token-1")
        credentials.rejections.asScala.toSeq shouldBe Seq("claims" -> Seq("Bearer token-1"))
      } finally {
        channel.shutdownNow()
        server.shutdownNow()
      }
    }

    "keep one client for a server, apart from a service with the same name" in {
      val p = provider(new Credentials)
      val server = p.grpcClientForServer(client, "claims")
      (p.grpcClientForServer(client, "claims") should be).theSameInstanceAs(server)
      p.grpcClientFor(client, "claims").settings.serviceName shouldBe "claims"
    }

    "use a mock of the testkit for the server name, without credentials" in {
      val credentials = new Credentials
      val mock = FakeGrpcClient.create(null, system)
      val p = provider(credentials, Map(GrpcClientProviderImpl.ClientKey(client, "claims") -> mock))
      (p.grpcClientForServer(client, "claims") should be).theSameInstanceAs(mock)
      credentials.calls.asScala shouldBe empty
    }

    "keep the trace headers but leave out the caller identity, for a call from a component" in {
      val traceContext = Span
        .wrap(SpanContext
          .create("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331", TraceFlags.getSampled, TraceState.getDefault))
        .storeInContext(OtelContext.root())
      val scoped = provider(new Credentials).withCallContext(Some(traceContext), Some("spiffe://caller"))
      Seq("open", "claims").foreach { server =>
        val names = scoped.grpcClientForServer(client, server).headers.asScala.map(_.getKey).toSeq
        names should contain("traceparent")
        names should not contain SpiSpiffeContext.CallerSpiffeHeaderName
      }
      // the same provider does send the caller identity to a service of the project
      scoped.grpcClientFor(client, "my-service").headers.asScala.map(_.getKey) should contain(
        SpiSpiffeContext.CallerSpiffeHeaderName)
    }

    "not exist for a name that the configuration does not define" in {
      intercept[IllegalArgumentException](
        provider(new Credentials).grpcClientForServer(client, "missing")).getMessage shouldBe
      "No gRPC server [missing] is defined in [akka.javasdk.grpc-client.servers]"
    }

    "not exist on a provider for a platform service" in {
      intercept[IllegalArgumentException](
        provider(new Credentials)
          .forPlatformService("my-platform-service")
          .grpcClientForServer(client, "claims")).getMessage should include("[my-platform-service]")
    }
  }
}
