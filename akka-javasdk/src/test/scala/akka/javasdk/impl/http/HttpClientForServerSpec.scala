/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.http

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.Future
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._

import akka.actor.testkit.typed.scaladsl.LogCapturing
import akka.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.HttpRequest
import akka.http.scaladsl.model.HttpResponse
import akka.http.scaladsl.model.headers.RawHeader
import akka.javasdk.impl.Settings
import akka.runtime.sdk.spi.DeploymentInfo
import akka.runtime.sdk.spi.SpiHttpClientSettings
import akka.runtime.sdk.spi.SpiRemoteClientAuth
import akka.runtime.sdk.spi.SpiRemoteClientCredentials
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class HttpClientForServerSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers with LogCapturing {

  // path and Authorization header of each request that reached the server
  private val requests = new ConcurrentLinkedQueue[(String, Option[String])]()

  private val binding = Http()
    .newServerAt("localhost", 0)
    .bind { (request: HttpRequest) =>
      requests.add((request.uri.path.toString, request.headers.find(_.is("authorization")).map(_.value())))
      request.entity.discardBytes()
      Future.successful(HttpResponse(entity = "\"ok\""))
    }
    .futureValue

  private val serverUrl = s"http://localhost:${binding.localAddress.getPort}"

  override protected def afterAll(): Unit = {
    binding.unbind().futureValue
    super.afterAll()
  }

  // The runtime side: a new token for each call, and a record of the names that were asked for.
  private final class Credentials extends SpiRemoteClientCredentials {
    val calls = new ConcurrentLinkedQueue[String]()
    private val produced = new AtomicInteger(0)
    override def headers(serverName: String): Future[Seq[akka.http.scaladsl.model.HttpHeader]] = {
      calls.add(serverName)
      Future.successful(Seq(RawHeader("Authorization", s"Bearer token-${produced.incrementAndGet()}")))
    }
  }

  private def provider(credentials: Credentials) =
    new HttpClientProviderImpl(
      system,
      None,
      None,
      Settings(devModeSettings = None),
      new DeploymentInfo("abc", "abc", None),
      system.executionContext,
      servers = new HttpClientProviderImpl.Servers(
        Map(
          // The check for https is in RemoteHttpSettings, so a test can use a local server.
          "api" -> new SpiHttpClientSettings(serverUrl, new SpiRemoteClientAuth.Bearer("configured")),
          "open" -> new SpiHttpClientSettings(serverUrl, SpiRemoteClientAuth.NoAuth)),
        credentials))

  private def requestsTo(path: String): Seq[Option[String]] =
    requests.asScala.toSeq.collect { case (`path`, authorization) => authorization }

  "The HTTP client of a server of the configuration" should {

    "add the credentials that the runtime produces, for each request" in {
      val credentials = new Credentials
      val client = provider(credentials).httpClientForServer("api")

      client.GET("/first").invokeAsync().asScala.futureValue.status().isSuccess() shouldBe true
      client.GET("/first").invokeAsync().asScala.futureValue

      requestsTo("/first") shouldBe Seq(Some("Bearer token-1"), Some("Bearer token-2"))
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

      requestsTo("/typed") shouldBe Seq(Some("Bearer token-1"))
    }

    "not ask the runtime for a server without credentials" in {
      val credentials = new Credentials
      provider(credentials).httpClientForServer("open").GET("/open").invokeAsync().asScala.futureValue

      requestsTo("/open") shouldBe Seq(None)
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
