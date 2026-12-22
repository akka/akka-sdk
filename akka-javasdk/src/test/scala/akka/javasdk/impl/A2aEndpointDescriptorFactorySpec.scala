/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl

import scala.concurrent.ExecutionContext

import akka.javasdk.impl.a2a.TestA2aEndpoints
import akka.runtime.sdk.spi.A2aEndpointConstructionContext
import akka.runtime.sdk.spi.A2aEndpointDescriptor
import akka.runtime.sdk.spi.A2aEndpointDescriptor.AgentMessage
import akka.runtime.sdk.spi.A2aEndpointDescriptor.DataContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Part
import akka.runtime.sdk.spi.A2aEndpointDescriptor.RawContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TextContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.UrlContent
import akka.runtime.sdk.spi.HttpRequestHeaders
import akka.runtime.sdk.spi.JwtClaims
import akka.runtime.sdk.spi.RequestPrincipal
import akka.runtime.sdk.spi.RequestPrincipalService
import akka.runtime.sdk.spi.SpiSpiffeContext
import io.opentelemetry.api.trace.Span
import io.opentelemetry.context.Context
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class A2aEndpointDescriptorFactorySpec extends AnyWordSpec with Matchers with ScalaFutures {

  private implicit val ec: ExecutionContext = ExecutionContext.parasitic

  private def claims(values: Map[String, String]): JwtClaims = new JwtClaims {
    override def getAllClaimNames: Seq[String] = values.keys.toSeq
    override def hasClaim(name: String): Boolean = values.contains(name)
    override def getIntClaim(name: String): Option[Int] = None
    override def getLongClaim(name: String): Option[Long] = None
    override def getDoubleClaim(name: String): Option[Double] = None
    override def getStringClaim(name: String): Option[String] = values.get(name)
    override def getStringClaims(name: String): Seq[String] = values.get(name).toSeq
    override def getBooleanClaim(name: String): Option[Boolean] = None
    override def getRawClaim(name: String): Option[String] = values.get(name)
  }

  private def context(
      jwtClaims: Option[JwtClaims] = None,
      service: Option[String] = None,
      source: Option[String] = None): A2aEndpointConstructionContext =
    new A2aEndpointConstructionContext {
      override def telemetryContext: Context = Context.root()
      override def openTelemetrySpan: Option[Span] = None
      override def principal: RequestPrincipal =
        new RequestPrincipal(source, service.map(new RequestPrincipalService(_, "my-project", local = true)))
      override def jwt: Option[JwtClaims] = jwtClaims
      override def requestHeaders: HttpRequestHeaders = null
      override def spiffeContext: Option[SpiSpiffeContext] = None
    }

  private def message(contextId: String, text: String = "hello") =
    new A2aEndpointDescriptor.UserMessage("m1", contextId, None, Seq(new Part(new TextContent(text))), Map.empty)

  private def textOf(reply: A2aEndpointDescriptor.Response): String =
    reply.asInstanceOf[AgentMessage].parts.head.content.asInstanceOf[TextContent].text

  private lazy val claimsDescriptor = A2aEndpointDescriptorFactory(
    classOf[TestA2aEndpoints.ClaimsEndpoint],
    (_: A2aEndpointConstructionContext, call: A2aEndpointDescriptorFactory.CallContext) => {
      val endpoint = new TestA2aEndpoints.ClaimsEndpoint
      endpoint._internalSetRequestContext(new TestRequestContext(call))
      endpoint
    })

  private def reply(context: A2aEndpointConstructionContext, message: A2aEndpointDescriptor.UserMessage): String =
    textOf(claimsDescriptor.instanceFactory(context).sendMessage(message).futureValue)

  "The A2A endpoint descriptor factory" should {

    "describe the endpoint from the annotation" in {
      claimsDescriptor.endpointPath shouldBe "/a2a/claims"
      claimsDescriptor.implementationName shouldBe classOf[TestA2aEndpoints.ClaimsEndpoint].getName
      val card = claimsDescriptor.card
      card.name shouldBe "Claims"
      card.description shouldBe "Answers questions about claims"
      card.version shouldBe "1.2.3"
      card.provider.map(p => (p.organization, p.url)) shouldBe Some(("Example Inc", "https://example.com"))
      val skill = card.skills.head
      (skill.id, skill.name, skill.tags, skill.examples) shouldBe
      (("status", "Claim status", Seq("claims"), Seq("What is the status of claim 17?")))
      claimsDescriptor.componentOptions.aclOpt shouldBe defined
      claimsDescriptor.componentOptions.jwtOpt shouldBe defined
    }

    "default to the root path, no provider and no options" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
          new TestA2aEndpoints.RootEndpoint)
      descriptor.endpointPath shouldBe "/"
      descriptor.card.provider shouldBe None
      descriptor.card.skills shouldBe empty
      descriptor.componentOptions.aclOpt shouldBe None
      descriptor.componentOptions.jwtOpt shouldBe None
    }

    "fail for two skills with the same id" in {
      val exception = intercept[ValidationException] {
        A2aEndpointDescriptorFactory(
          classOf[TestA2aEndpoints.DuplicateSkillsEndpoint],
          (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
            new TestA2aEndpoints.DuplicateSkillsEndpoint)
      }
      exception.getMessage should include("same")
    }

    "give the endpoint the text and the context id of the message" in {
      val jwt = Some(claims(Map("iss" -> "https://issuer.example.com", "sub" -> "alice")))
      val text = textOf(claimsDescriptor.instanceFactory(context(jwt)).sendMessage(message("ctx-1")).futureValue)
      text should include("context=ctx-1")
      text should include("text=hello")
    }

    "scope the session by caller and context id" in {
      def session(jwt: Map[String, String], contextId: String) =
        reply(context(Some(claims(jwt))), message(contextId)).split(",").head

      val alice = Map("iss" -> "https://issuer.example.com", "sub" -> "alice")
      val bob = Map("iss" -> "https://issuer.example.com", "sub" -> "bob")
      val aliceOtherIssuer = Map("iss" -> "https://other.example.com", "sub" -> "alice")

      session(alice, "ctx-1") shouldBe session(alice, "ctx-1")
      session(alice, "ctx-1") should not be session(alice, "ctx-2")
      session(alice, "ctx-1") should not be session(bob, "ctx-1")
      session(alice, "ctx-1") should not be session(aliceOtherIssuer, "ctx-1")
    }

    "scope the session of a calling service by its name" in {
      def session(service: String) = reply(context(service = Some(service)), message("ctx-1")).split(",").head
      session("billing") shouldBe session("billing")
      session("billing") should not be session("shipping")
    }

    "not mix up callers whose issuer and subject share colons" in {
      def call(iss: String, sub: String) =
        A2aEndpointDescriptorFactory.callContext(context(Some(claims(Map("iss" -> iss, "sub" -> sub)))), "ctx-1")

      val first = call("urn:acme", "eu:alice")
      val second = call("urn:acme:eu", "alice")
      first.callerId should not be second.callerId
      first.sessionId should not be second.sessionId
    }

    "identify a call from the service itself" in {
      def call() = A2aEndpointDescriptorFactory.callContext(context(source = Some("self")), "ctx-1")
      call().callerId shouldBe Some("self")
      call().sessionId shouldBe call().sessionId
    }

    "give an anonymous caller a new session for each request" in {
      def session() = reply(context(), message("ctx-1")).split(",").head
      session() should not be session()
    }

    "convert structured parts and metadata in both directions" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) => {
          new TestA2aEndpoints.RootEndpoint {
            override def onMessage(message: akka.javasdk.a2a.A2aMessage): akka.javasdk.a2a.A2aReply = {
              val parts = message.parts()
              parts.get(0).metadata().get("k") shouldBe "v"
              parts.get(1).content() shouldBe new akka.javasdk.a2a.A2aPart.Content.Data(
                java.util.List.of(Integer.valueOf(1), Integer.valueOf(2)))
              parts.get(2).content() shouldBe new akka.javasdk.a2a.A2aPart.Content.Url("https://x/f.txt")
              parts.get(2).mediaType().get() shouldBe "text/plain"
              parts.get(2).filename().get() shouldBe "f.txt"
              parts.get(0).metadata().get("nested").asInstanceOf[java.util.Map[String, Object]].get("list") shouldBe
              java.util.List.of(Integer.valueOf(1))
              message.metadata().get("skillId") shouldBe "status"
              message.metadata().get("route").asInstanceOf[java.util.Map[String, Object]].get("skill") shouldBe "status"
              akka.javasdk.a2a.A2aReply.of(
                akka.javasdk.a2a.A2aPart.data(java.util.Map.of("answer", java.util.List.of(Integer.valueOf(42)))),
                akka.javasdk.a2a.A2aPart
                  .url("https://x/g.txt")
                  .withMediaType("text/plain")
                  .withFilename("g.txt")
                  .withMetadata(java.util.Map.of("nested", java.util.Map.of("list", java.util.List.of("a")))))
            }
          }
        })
      val input = new A2aEndpointDescriptor.UserMessage(
        "m1",
        "ctx-1",
        None,
        Seq(
          new Part(new TextContent("a"), None, None, Map("k" -> "v", "nested" -> Map("list" -> Vector(1)))),
          new Part(new DataContent(Vector(1, 2))),
          new Part(new UrlContent("https://x/f.txt"), Some("text/plain"), Some("f.txt"), Map.empty)),
        Map("skillId" -> "status", "route" -> Map("skill" -> "status")))
      val response = descriptor.instanceFactory(context()).sendMessage(input).futureValue.asInstanceOf[AgentMessage]
      response.parts.head.content.asInstanceOf[DataContent].value shouldBe Map("answer" -> Vector(42))
      val file = response.parts(1)
      file.content.asInstanceOf[UrlContent].url shouldBe "https://x/g.txt"
      (file.mediaType, file.filename) shouldBe ((Some("text/plain"), Some("g.txt")))
      file.metadata shouldBe Map("nested" -> Map("list" -> Vector("a")))
    }

    "keep the separator between the caller id and the context id in the session" in {
      // the same bytes without a separator
      A2aEndpointDescriptorFactory.sessionIdFor("jwt:iss:a", "bctx") should not be
      A2aEndpointDescriptorFactory.sessionIdFor("jwt:iss:ab", "ctx")
    }

    "not mix up callers when a subject holds the separator of the session" in {
      def call(sub: String, contextId: String) =
        A2aEndpointDescriptorFactory.callContext(context(Some(claims(Map("iss" -> "i", "sub" -> sub)))), contextId)

      val first = call("X", "Y\u0000Z")
      val second = call("X\u0000Y", "Z")
      first.callerId should not be second.callerId
      first.sessionId should not be second.sessionId
    }

    "identify a caller by the JWT before the calling service" in {
      val call = A2aEndpointDescriptorFactory.callContext(
        context(Some(claims(Map("iss" -> "i", "sub" -> "alice"))), service = Some("billing")),
        "ctx-1")
      call.callerId shouldBe Some("jwt:i:alice")
    }

    "name the caller by the kind of identity" in {
      def callerId(ctx: A2aEndpointConstructionContext) =
        A2aEndpointDescriptorFactory.callContext(ctx, "ctx-1").callerId
      callerId(context(Some(claims(Map("iss" -> "urn:acme", "sub" -> "eu:alice"))))) shouldBe
      Some("jwt:urn%3Aacme:eu%3Aalice")
      callerId(context(Some(claims(Map("sub" -> "alice"))))) shouldBe Some("jwt::alice")
      callerId(context(service = Some("billing"))) shouldBe Some("service:billing")
      callerId(context(source = Some("self"))) shouldBe Some("self")
      callerId(context(Some(claims(Map("iss" -> "i"))))) shouldBe None
    }

    "convert parts with the content of a file" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
          new TestA2aEndpoints.RootEndpoint {
            override def onMessage(message: akka.javasdk.a2a.A2aMessage): akka.javasdk.a2a.A2aReply = {
              message.parts().get(0).content() shouldBe new akka.javasdk.a2a.A2aPart.Content.Raw("aGVsbG8=")
              akka.javasdk.a2a.A2aReply.of(akka.javasdk.a2a.A2aPart.raw("d29ybGQ=").withFilename("w.txt"))
            }
          })
      val input =
        new A2aEndpointDescriptor.UserMessage("m1", "ctx-1", None, Seq(new Part(new RawContent("aGVsbG8="))), Map.empty)
      val response = descriptor.instanceFactory(context()).sendMessage(input).futureValue.asInstanceOf[AgentMessage]
      response.parts.head.content.asInstanceOf[RawContent].base64 shouldBe "d29ybGQ="
      response.parts.head.filename shouldBe Some("w.txt")
    }

    "take the text of the text parts of a message with other parts" in {
      val message = new akka.javasdk.a2a.A2aMessage(
        "m1",
        "ctx-1",
        java.util.List.of(
          akka.javasdk.a2a.A2aPart.text("one"),
          akka.javasdk.a2a.A2aPart.data(java.util.Map.of("a", Integer.valueOf(1))),
          akka.javasdk.a2a.A2aPart.url("https://x/f.txt"),
          akka.javasdk.a2a.A2aPart.raw("aGVsbG8="),
          akka.javasdk.a2a.A2aPart.text("two")),
        java.util.Map.of())
      message.text() shouldBe "one\ntwo"
    }

    "reject null in a part and in a reply" in {
      intercept[NullPointerException](akka.javasdk.a2a.A2aReply.text(null))
      intercept[NullPointerException](akka.javasdk.a2a.A2aPart.url(null))
      intercept[NullPointerException](akka.javasdk.a2a.A2aPart.raw(null))
      intercept[NullPointerException](akka.javasdk.a2a.A2aPart.text("a").withMetadata(null))
      intercept[NullPointerException](akka.javasdk.a2a.A2aReply.text("a").withMetadata(null))
      intercept[NullPointerException](akka.javasdk.a2a.A2aPart.of(null))
      // null is a JSON value
      akka.javasdk.a2a.A2aPart.data(null).content() shouldBe new akka.javasdk.a2a.A2aPart.Content.Data(null)
    }

    "fail for @Acl or @JWT on a method" in {
      intercept[ValidationException] {
        A2aEndpointDescriptorFactory(
          classOf[TestA2aEndpoints.AclOnMethodEndpoint],
          (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
            new TestA2aEndpoints.AclOnMethodEndpoint)
      }.getMessage should include("onMessage")
      intercept[ValidationException] {
        A2aEndpointDescriptorFactory(
          classOf[TestA2aEndpoints.JwtOnMethodEndpoint],
          (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
            new TestA2aEndpoints.JwtOnMethodEndpoint)
      }.getMessage should include("onMessage")
    }

    "fail for a provider organization without a provider url" in {
      intercept[ValidationException] {
        A2aEndpointDescriptorFactory(
          classOf[TestA2aEndpoints.HalfProviderEndpoint],
          (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
            new TestA2aEndpoints.HalfProviderEndpoint)
      }.getMessage should include("providerUrl")
    }

    "fail when the endpoint replies with content of an unknown kind" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
          new TestA2aEndpoints.RootEndpoint {
            override def onMessage(message: akka.javasdk.a2a.A2aMessage): akka.javasdk.a2a.A2aReply =
              akka.javasdk.a2a.A2aReply
                .of(akka.javasdk.a2a.A2aPart.of(new akka.javasdk.a2a.A2aPart.Content.Unknown("future")))
          })
      descriptor
        .instanceFactory(context())
        .sendMessage(message("ctx-1"))
        .failed
        .futureValue shouldBe an[IllegalArgumentException]
    }

    "fail when the endpoint returns null" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
          new TestA2aEndpoints.RootEndpoint)
      descriptor
        .instanceFactory(context())
        .sendMessage(message("ctx-1"))
        .failed
        .futureValue shouldBe an[IllegalStateException]
    }
  }
}
