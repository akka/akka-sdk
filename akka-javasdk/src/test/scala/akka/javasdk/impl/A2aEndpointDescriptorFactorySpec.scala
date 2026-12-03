/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl

import java.util
import java.util.Optional

import scala.concurrent.ExecutionContext

import akka.javasdk.a2a.A2aTask
import akka.javasdk.impl.a2a.TestA2aEndpoints
import akka.runtime.sdk.spi.A2aEndpointConstructionContext
import akka.runtime.sdk.spi.A2aEndpointDescriptor
import akka.runtime.sdk.spi.A2aEndpointDescriptor.DataContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Part
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Reply
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Task
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskState
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TextContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.UrlContent
import akka.runtime.sdk.spi.HttpRequestHeaders
import akka.runtime.sdk.spi.JwtClaims
import akka.runtime.sdk.spi.RequestPrincipal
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
      service: Option[String] = None): A2aEndpointConstructionContext =
    new A2aEndpointConstructionContext {
      override def telemetryContext: Context = Context.root()
      override def openTelemetrySpan: Option[Span] = None
      override def principal: RequestPrincipal = new RequestPrincipal(None, service)
      override def jwt: Option[JwtClaims] = jwtClaims
      override def requestHeaders: HttpRequestHeaders = null
      override def spiffeContext: Option[SpiSpiffeContext] = None
    }

  private def message(contextId: String, text: String = "hello") =
    new A2aEndpointDescriptor.Message("m1", contextId, None, Seq(new Part(new TextContent(text))), Map.empty)

  private def textOf(parts: Seq[Part]): String =
    parts.head.content.asInstanceOf[TextContent].text

  private lazy val claimsDescriptor = A2aEndpointDescriptorFactory(
    classOf[TestA2aEndpoints.ClaimsEndpoint],
    (_: A2aEndpointConstructionContext, call: A2aEndpointDescriptorFactory.CallContext) => {
      val endpoint = new TestA2aEndpoints.ClaimsEndpoint
      endpoint._internalSetRequestContext(new TestRequestContext(call))
      endpoint
    })

  private lazy val taskDescriptor = A2aEndpointDescriptorFactory(
    classOf[TestA2aEndpoints.TaskEndpoint],
    (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
      new TestA2aEndpoints.TaskEndpoint)

  private def reply(context: A2aEndpointConstructionContext, message: A2aEndpointDescriptor.Message): String =
    textOf(claimsDescriptor.instanceFactory(context).sendMessage(message).futureValue.asInstanceOf[Reply].parts)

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
      val text = reply(context(jwt), message("ctx-1"))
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

    "give an anonymous caller a new session for each request" in {
      def session() = reply(context(), message("ctx-1")).split(",").head
      session() should not be session()
    }

    "convert structured parts and metadata in both directions" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) => {
          new TestA2aEndpoints.RootEndpoint {
            override def onMessage(message: akka.javasdk.a2a.A2aUserMessage): akka.javasdk.a2a.A2aAgentMessage = {
              val parts = message.parts()
              parts.get(0).metadata().get("k") shouldBe "v"
              parts.get(1).content() shouldBe new akka.javasdk.a2a.A2aPart.Content.Data(
                java.util.List.of(Integer.valueOf(1), Integer.valueOf(2)))
              parts.get(2).content() shouldBe new akka.javasdk.a2a.A2aPart.Content.Url("https://x/f.txt")
              parts.get(2).mediaType().get() shouldBe "text/plain"
              parts.get(2).filename().get() shouldBe "f.txt"
              message.metadata().get("skillId") shouldBe "status"
              akka.javasdk.a2a.A2aAgentMessage.of(
                akka.javasdk.a2a.A2aPart.data(java.util.Map.of("answer", java.util.List.of(Integer.valueOf(42)))),
                akka.javasdk.a2a.A2aPart.url("https://x/g.txt").withMediaType("text/plain").withFilename("g.txt"))
            }
          }
        })
      val input = new A2aEndpointDescriptor.Message(
        "m1",
        "ctx-1",
        None,
        Seq(
          new Part(new TextContent("a"), None, None, Map("k" -> "v")),
          new Part(new DataContent(Vector(1, 2))),
          new Part(new UrlContent("https://x/f.txt"), Some("text/plain"), Some("f.txt"), Map.empty)),
        Map("skillId" -> "status"))
      val response = descriptor.instanceFactory(context()).sendMessage(input).futureValue.asInstanceOf[Reply]
      response.parts.head.content.asInstanceOf[DataContent].value shouldBe Map("answer" -> Vector(42))
      val file = response.parts(1)
      file.content.asInstanceOf[UrlContent].url shouldBe "https://x/g.txt"
      (file.mediaType, file.filename) shouldBe ((Some("text/plain"), Some("g.txt")))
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

    "convert a task returned from onMessage" in {
      val response = taskDescriptor.instanceFactory(context()).sendMessage(message("ctx-2")).futureValue

      val task = response.asInstanceOf[Task]
      (task.id, task.contextId, task.metadata) shouldBe (("t1", "ctx-2", Map("k" -> "v")))
      task.status.state shouldBe TaskState.Working
      textOf(task.status.messageParts) shouldBe "status text"

      val artifact = task.artifacts.head
      (artifact.id, artifact.name) shouldBe (("a1", Some("report")))
      textOf(artifact.parts) shouldBe "artifact text"
    }

    "convert a task returned from getTask" in {
      val task = taskDescriptor.instanceFactory(context()).getTask("t2").futureValue.get

      (task.id, task.contextId) shouldBe (("t2", "ctx-1"))
      task.status.state shouldBe TaskState.Completed
      textOf(task.artifacts.head.parts) shouldBe "artifact text"
    }

    "convert each task state" in {
      val expectedStates = Map[A2aTask.State, TaskState](
        A2aTask.State.SUBMITTED -> TaskState.Submitted,
        A2aTask.State.WORKING -> TaskState.Working,
        A2aTask.State.INPUT_REQUIRED -> TaskState.InputRequired,
        A2aTask.State.AUTH_REQUIRED -> TaskState.AuthRequired,
        A2aTask.State.COMPLETED -> TaskState.Completed,
        A2aTask.State.FAILED -> TaskState.Failed,
        A2aTask.State.CANCELED -> TaskState.Canceled,
        A2aTask.State.REJECTED -> TaskState.Rejected)

      A2aTask.State.values().foreach { state =>
        val status = new A2aTask.Status(state, util.List.of())
        val descriptor = A2aEndpointDescriptorFactory(
          classOf[TestA2aEndpoints.RootEndpoint],
          (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
            new TestA2aEndpoints.RootEndpoint {
              override def getTask(taskId: String): Optional[A2aTask] =
                Optional.of(new A2aTask(taskId, "ctx-1", status, util.List.of(), util.Map.of()))
            })
        val task = descriptor.instanceFactory(context()).getTask("t1").futureValue.get

        withClue(s"$state: ") {
          task.status.state shouldBe expectedStates(state)
        }
      }
    }

    "have no tasks by default" in {
      claimsDescriptor.instanceFactory(context()).getTask("t1").futureValue shouldBe None
    }

    "fail when getTask returns null" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
          new TestA2aEndpoints.RootEndpoint {
            override def getTask(taskId: String): Optional[A2aTask] = null
          })
      descriptor.instanceFactory(context()).getTask("t1").failed.futureValue shouldBe an[IllegalStateException]
    }

    "have a caller but no context id and no session id in getTask" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, call: A2aEndpointDescriptorFactory.CallContext) => {
          val endpoint = new TestA2aEndpoints.RootEndpoint {
            override def getTask(taskId: String): Optional[A2aTask] = {
              requestContext().callerId() shouldBe Optional.of("service:billing")
              intercept[IllegalStateException](requestContext().contextId())
              intercept[IllegalStateException](requestContext().sessionId())
              Optional.empty()
            }
          }
          endpoint._internalSetRequestContext(new TestRequestContext(call))
          endpoint
        })
      descriptor.instanceFactory(context(service = Some("billing"))).getTask("t1").futureValue shouldBe None
    }

    "reject a task without an id" in {
      val status = new A2aTask.Status(A2aTask.State.WORKING, util.List.of())
      val exception = intercept[NullPointerException] {
        new A2aTask(null, "ctx-1", status, util.List.of(), util.Map.of())
      }
      exception.getMessage should include("taskId")
    }
  }
}
