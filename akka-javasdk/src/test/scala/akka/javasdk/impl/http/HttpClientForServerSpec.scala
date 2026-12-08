/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.http

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._

import akka.actor.testkit.typed.scaladsl.LogCapturing
import akka.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import akka.http.javadsl.model.HttpEntities
import akka.http.javadsl.model.{ ContentTypes => JContentTypes }
import akka.http.javadsl.model.{ HttpRequest => JHttpRequest }
import akka.http.javadsl.model.{ HttpResponse => JHttpResponse }
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.HttpRequest
import akka.http.scaladsl.model.HttpResponse
import akka.http.scaladsl.model.StatusCodes
import akka.http.scaladsl.model.headers.RawHeader
import akka.javasdk.impl.Settings
import akka.runtime.sdk.spi.DeploymentInfo
import akka.runtime.sdk.spi.SpiHttpClientSettings
import akka.runtime.sdk.spi.SpiRemoteClientAuth
import akka.runtime.sdk.spi.SpiRemoteClientCredentials
import akka.stream.scaladsl.Source
import akka.util.ByteString
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class HttpClientForServerSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers with LogCapturing {

  // path and Authorization headers of each request that reached the server
  private val requests = new ConcurrentLinkedQueue[(String, Seq[String])]()

  // path and body of each request that reached the server
  private val bodies = new ConcurrentLinkedQueue[(String, String)]()

  private val binding = Http()
    .newServerAt("localhost", 0)
    .bind { (request: HttpRequest) =>
      val path = request.uri.path.toString
      requests.add((path, request.headers.filter(_.is("authorization")).map(_.value())))
      // "/flaky" fails for its first request
      val failed = path == "/fails" || (path == "/flaky" && requestsTo(path).size == 1)
      // "/revoked..." answers 401 to its first request, "/refused..." to every request
      val unauthorized = path.startsWith("/refused") || (path.startsWith("/revoked") && requestsTo(path).size == 1)
      request.entity
        .toStrict(3.seconds)
        .map { entity =>
          bodies.add((path, entity.data.utf8String))
          if (unauthorized) HttpResponse(StatusCodes.Unauthorized, entity = "unauthorized")
          else if (path == "/forbidden") HttpResponse(StatusCodes.Forbidden, entity = "forbidden")
          else if (failed) HttpResponse(StatusCodes.InternalServerError, entity = "failed")
          else HttpResponse(entity = "\"ok\"")
        }(system.executionContext)
    }
    .futureValue

  private val serverUrl = s"http://localhost:${binding.localAddress.getPort}"

  override protected def afterAll(): Unit = {
    binding.unbind().futureValue
    super.afterAll()
  }

  // The runtime side: a new token for each call, and a record of the names that were asked for.
  private final class Credentials(available: Boolean = true, renew: Boolean = false)
      extends SpiRemoteClientCredentials {
    val calls = new ConcurrentLinkedQueue[String]()
    // server name and Authorization values of each report of a 401
    val rejections = new ConcurrentLinkedQueue[(String, Seq[String])]()
    override def rejected(serverName: String, headers: Seq[akka.http.scaladsl.model.HttpHeader]): Boolean = {
      rejections.add((serverName, headers.map(_.value())))
      renew
    }
    private val produced = new AtomicInteger(0)
    override def headers(serverName: String): Future[Seq[akka.http.scaladsl.model.HttpHeader]] = {
      calls.add(serverName)
      if (available) Future.successful(Seq(RawHeader("Authorization", s"Bearer token-${produced.incrementAndGet()}")))
      else Future.failed(new RuntimeException("no credentials"))
    }
  }

  private def provider(
      credentials: Credentials,
      mocks: Map[String, java.util.function.Function[JHttpRequest, JHttpResponse]] = Map.empty) =
    new HttpClientProviderImpl(
      system,
      None,
      None,
      Settings(devModeSettings = None),
      new DeploymentInfo("abc", "abc", None),
      system.executionContext,
      httpMockLookup = mocks.get,
      servers = new HttpClientProviderImpl.Servers(
        Map(
          // The check for https is in RemoteHttpSettings, so a test can use a local server.
          "api" -> new SpiHttpClientSettings(serverUrl, new SpiRemoteClientAuth.Bearer("configured")),
          "open" -> new SpiHttpClientSettings(serverUrl, SpiRemoteClientAuth.NoAuth),
          // a URL with a key in its path
          "keyed" -> new SpiHttpClientSettings(s"$serverUrl/SECRET-KEY", SpiRemoteClientAuth.NoAuth)),
        credentials))

  private def requestsTo(path: String): Seq[Seq[String]] =
    requests.asScala.toSeq.collect { case (`path`, authorization) => authorization }

  private def bodiesTo(path: String): Seq[String] =
    bodies.asScala.toSeq.collect { case (`path`, body) => body }

  "The HTTP client of a server of the configuration" should {

    "add the credentials that the runtime produces, for each request" in {
      val credentials = new Credentials
      val client = provider(credentials).httpClientForServer("api")

      client.GET("/first").invokeAsync().asScala.futureValue.status().isSuccess() shouldBe true
      client.GET("/first").invokeAsync().asScala.futureValue

      requestsTo("/first") shouldBe Seq(Seq("Bearer token-1"), Seq("Bearer token-2"))
      credentials.calls.asScala.toSeq shouldBe Seq("api", "api")
    }

    "keep the credentials when the request builder changes, such as with a response type" in {
      val credentials = new Credentials
      val client = provider(credentials).httpClientForServer("api")

      client
        .GET("/typed")
        .addHeader("x-other", "kept")
        .responseBodyAs(classOf[String])
        .invokeAsync()
        .asScala
        .futureValue

      requestsTo("/typed") shouldBe Seq(Seq("Bearer token-1"))
    }

    "not ask the runtime for a server without credentials" in {
      val credentials = new Credentials
      provider(credentials).httpClientForServer("open").GET("/open").invokeAsync().asScala.futureValue

      requestsTo("/open") shouldBe Seq(Nil)
      credentials.calls.asScala shouldBe empty
    }

    "fail a request that was changed to go to another host, without the credentials" in {
      val credentials = new Credentials
      val client = provider(credentials).httpClientForServer("api")

      val failure = client
        .GET("/moved")
        .modifyRequest(request => request.withUri("http://other.example.com/moved"))
        .invokeAsync()
        .asScala
        .failed
        .futureValue

      failure shouldBe an[IllegalArgumentException]
      failure.getMessage should include("[api]")
      credentials.calls.asScala shouldBe empty
      requestsTo("/moved") shouldBe empty
    }

    "fail a request that was changed to another port or scheme of the same host" in {
      val credentials = new Credentials
      val client = provider(credentials).httpClientForServer("api")

      Seq("http://localhost:1/moved", s"https://localhost:${binding.localAddress.getPort}/moved").foreach { url =>
        client
          .GET("/moved")
          .modifyRequest(request => request.withUri(url))
          .invokeAsync()
          .asScala
          .failed
          .futureValue shouldBe an[IllegalArgumentException]
      }
      credentials.calls.asScala shouldBe empty
    }

    "fail a request with a Host header for another host, without the credentials" in {
      val credentials = new Credentials
      val client = provider(credentials).httpClientForServer("api")

      val failure =
        client.GET("/other-host").addHeader("Host", "evil.example.com").invokeAsync().asScala.failed.futureValue

      failure shouldBe an[IllegalArgumentException]
      failure.getMessage should include("[api]")
      credentials.calls.asScala shouldBe empty
      requestsTo("/other-host") shouldBe empty

      // a Host header for the server itself is fine
      client
        .GET("/same-host")
        .addHeader("Host", s"localhost:${binding.localAddress.getPort}")
        .invokeAsync()
        .asScala
        .futureValue
      requestsTo("/same-host") shouldBe Seq(Seq("Bearer token-1"))
    }

    "fail a changed request to a server without credentials too" in {
      val failure = provider(new Credentials)
        .httpClientForServer("open")
        .GET("/moved-open")
        .modifyRequest(request => request.withUri("http://other.example.com/moved-open"))
        .invokeAsync()
        .asScala
        .failed
        .futureValue

      failure shouldBe an[IllegalArgumentException]
      failure.getMessage should include("[open]")
    }

    "not show the URL of the server for a request path that is not valid" in {
      val client = provider(new Credentials).httpClientForServer("keyed")

      Seq("/claims/a b", "/claims/50%").foreach { path =>
        val failure = intercept[IllegalArgumentException](client.GET(path))
        failure.getMessage should include("[keyed]")
        (failure.getMessage should not).include("SECRET-KEY")
        (failure.getMessage should not).include("localhost")
        failure.getCause shouldBe null
      }
    }

    "not show the URL of the server in the toString of a request" in {
      val request = provider(new Credentials).httpClientForServer("keyed").GET("/claims/7").addHeader("x-a", "b")

      request.toString should include("[keyed]")
      (request.toString should not).include("SECRET-KEY")
      (request.toString should not).include("localhost")
    }

    "name the server and not its URL when the response has another content type than expected" in {
      val client = provider(new Credentials).httpClientForServer("keyed")
      val failures = Seq(
        client.GET("/text").responseBodyAs(classOf[java.lang.Integer]).invokeAsync().asScala.failed.futureValue,
        client.GET("/text").responseBodyAsListOf(classOf[String]).invokeAsync().asScala.failed.futureValue)

      failures.foreach { failure =>
        failure.getMessage should include("[keyed]")
        failure.getMessage should include("content type")
        (failure.getMessage should not).include("SECRET-KEY")
        (failure.getMessage should not).include("localhost")
      }
    }

    "keep the servers in a provider for a component, with a telemetry context and a caller header" in {
      val credentials = new Credentials
      val forComponent = provider(credentials)
        .withCallerSpiffeHeader("spiffe://example.com/caller")
        .withTelemetryContext(io.opentelemetry.context.Context.root())

      forComponent.httpClientForServer("api").GET("/component").invokeAsync().asScala.futureValue

      requestsTo("/component") shouldBe Seq(Seq("Bearer token-1"))
    }

    "replace an Authorization header of the request with the credentials" in {
      val client = provider(new Credentials).httpClientForServer("api")

      client.GET("/own").addHeader("Authorization", "Bearer mine").invokeAsync().asScala.futureValue

      requestsTo("/own") shouldBe Seq(Seq("Bearer token-1"))
    }

    "ask the runtime for the credentials again for a retry" in {
      val client = provider(new Credentials).httpClientForServer("api")

      client.GET("/flaky").withRetry(1).responseBodyAs(classOf[String]).invokeAsync().asScala.futureValue

      requestsTo("/flaky") shouldBe Seq(Seq("Bearer token-1"), Seq("Bearer token-2"))
    }

    "send the request again with new credentials when the server answers 401 and the runtime renews them" in {
      val credentials = new Credentials(renew = true)
      val client = provider(credentials).httpClientForServer("api")

      client.GET("/revoked").responseBodyAs(classOf[String]).invokeAsync().asScala.futureValue.body shouldBe "\"ok\""

      requestsTo("/revoked") shouldBe Seq(Seq("Bearer token-1"), Seq("Bearer token-2"))
      credentials.rejections.asScala.toSeq shouldBe Seq("api" -> Seq("Bearer token-1"))
    }

    "send the request once more at most when the server answers 401 to the new credentials too" in {
      val credentials = new Credentials(renew = true)
      val client = provider(credentials).httpClientForServer("api")

      val failure = client.GET("/refused").responseBodyAs(classOf[String]).invokeAsync().asScala.failed.futureValue

      failure.getMessage should include("401")
      requestsTo("/refused") shouldBe Seq(Seq("Bearer token-1"), Seq("Bearer token-2"))
      credentials.rejections.asScala.toSeq shouldBe Seq("api" -> Seq("Bearer token-1"))
    }

    "send a request with a body again when the server answers 401 and the runtime renews the credentials" in {
      val credentials = new Credentials(renew = true)
      val client = provider(credentials).httpClientForServer("api")

      client.POST("/revoked-json").withRequestBody("""{"a":1}""").invokeAsync().asScala.futureValue

      requestsTo("/revoked-json") shouldBe Seq(Seq("Bearer token-1"), Seq("Bearer token-2"))
      bodiesTo("/revoked-json") shouldBe Seq("""{"a":1}""", """{"a":1}""")
    }

    "not report a status other than 401 and not send the request again" in {
      val credentials = new Credentials(renew = true)
      val client = provider(credentials).httpClientForServer("api")

      Seq("/forbidden", "/fails").foreach { path =>
        client
          .POST(path)
          .withRequestBody("body")
          .responseBodyAs(classOf[String])
          .invokeAsync()
          .asScala
          .failed
          .futureValue
        requestsTo(path) should have size 1
      }
      credentials.rejections shouldBe empty
    }

    "report a 401 and not send the request again when the runtime has no new credentials" in {
      val credentials = new Credentials(renew = false)
      val client = provider(credentials).httpClientForServer("api")

      client.GET("/refused-static").responseBodyAs(classOf[String]).invokeAsync().asScala.failed.futureValue

      requestsTo("/refused-static") shouldBe Seq(Seq("Bearer token-1"))
      credentials.rejections.asScala.toSeq shouldBe Seq("api" -> Seq("Bearer token-1"))
    }

    "report a 401 and not send a request with a streamed body again" in {
      val credentials = new Credentials(renew = true)
      val client = provider(credentials).httpClientForServer("api")

      client
        .POST("/revoked-stream")
        .modifyRequest(_.withEntity(HttpEntities
          .createChunked(JContentTypes.TEXT_PLAIN_UTF8, Source.single(ByteString("streamed")).asJava)))
        .responseBodyAs(classOf[String])
        .invokeAsync()
        .asScala
        .failed
        .futureValue
        .getMessage should include("401")

      requestsTo("/revoked-stream") shouldBe Seq(Seq("Bearer token-1"))
      // the next request gets new credentials
      credentials.rejections.asScala.toSeq shouldBe Seq("api" -> Seq("Bearer token-1"))
    }

    "not send the request when the runtime has no credentials" in {
      val client = provider(new Credentials(available = false)).httpClientForServer("api")

      client.GET("/unavailable").invokeAsync().asScala.failed.futureValue.getMessage should include("no credentials")
      requestsTo("/unavailable") shouldBe empty
    }

    "name the server and not its URL in the failure for an error response" in {
      Seq("api", "open").foreach { name =>
        val failure = provider(new Credentials)
          .httpClientForServer(name)
          .GET("/fails")
          .responseBodyAs(classOf[String])
          .invokeAsync()
          .asScala
          .failed
          .futureValue

        failure.getMessage should include(s"[$name]")
        failure.getMessage should include("500")
        (failure.getMessage should not).include("localhost")
        (failure.getMessage should not).include("/fails")
      }
    }

    "use a mock of the testkit for the server name, without credentials" in {
      val credentials = new Credentials
      val mocked = new ConcurrentLinkedQueue[JHttpRequest]()
      val mock: java.util.function.Function[JHttpRequest, JHttpResponse] = { request =>
        mocked.add(request)
        JHttpResponse.create().withEntity("\"mocked\"")
      }

      provider(credentials, Map("api" -> mock))
        .httpClientForServer("api")
        .GET("/mocked")
        .invokeAsync()
        .asScala
        .futureValue

      mocked.asScala.toSeq.map(_.getHeader("Authorization").isPresent) shouldBe Seq(false)
      credentials.calls.asScala shouldBe empty
      requestsTo("/mocked") shouldBe empty
    }

    "use a mock for a server name that is not a host name" in {
      val mock: java.util.function.Function[JHttpRequest, JHttpResponse] =
        _ => JHttpResponse.create().withEntity("\"mocked\"")

      Seq("my server", "claims:v1").foreach { name =>
        provider(new Credentials, Map(name -> mock))
          .httpClientForServer(name)
          .GET("/mocked")
          .invokeAsync()
          .asScala
          .futureValue
          .status()
          .isSuccess() shouldBe true
      }
    }

    "not exist for a name that the configuration does not define" in {
      val failure = intercept[IllegalArgumentException](provider(new Credentials).httpClientForServer("missing"))
      failure.getMessage should include("[missing]")
      failure.getMessage should include("akka.javasdk.http-client.servers")
    }

    "not exist on a provider for a platform service" in {
      intercept[IllegalArgumentException](
        provider(new Credentials).forPlatformService("platform").httpClientForServer("api"))
    }
  }
}
