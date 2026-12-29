/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl

import java.time.Instant
import java.util
import java.util.Optional
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import akka.NotUsed
import akka.actor.testkit.typed.scaladsl.LogCapturing
import akka.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import akka.javasdk.a2a.A2aAgentMessage
import akka.javasdk.a2a.A2aPart
import akka.javasdk.a2a.A2aTask
import akka.javasdk.a2a.A2aTaskUpdate
import akka.javasdk.a2a.A2aUserMessage
import akka.javasdk.a2a.AbstractA2aEndpoint
import akka.javasdk.impl.a2a.TestA2aEndpoints
import akka.runtime.sdk.spi.A2aEndpointConstructionContext
import akka.runtime.sdk.spi.A2aEndpointDescriptor
import akka.runtime.sdk.spi.A2aEndpointDescriptor.AgentMessage
import akka.runtime.sdk.spi.A2aEndpointDescriptor.CancelTaskRequest
import akka.runtime.sdk.spi.A2aEndpointDescriptor.CancelTaskResponse
import akka.runtime.sdk.spi.A2aEndpointDescriptor.CancelTaskResponse.Canceled
import akka.runtime.sdk.spi.A2aEndpointDescriptor.CurrentTask
import akka.runtime.sdk.spi.A2aEndpointDescriptor.DataContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Part
import akka.runtime.sdk.spi.A2aEndpointDescriptor.RawContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.SubscribeToTaskResponse
import akka.runtime.sdk.spi.A2aEndpointDescriptor.SubscribeToTaskResponse.TaskEnded
import akka.runtime.sdk.spi.A2aEndpointDescriptor.SubscribeToTaskResponse.TaskStream
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Task
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskArtifactUpdate
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskEvent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskState
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskStatusUpdate
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TextContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.UrlContent
import akka.runtime.sdk.spi.HttpRequestHeaders
import akka.runtime.sdk.spi.JwtClaims
import akka.runtime.sdk.spi.RequestPrincipal
import akka.runtime.sdk.spi.RequestPrincipalService
import akka.runtime.sdk.spi.SpiSpiffeContext
import akka.stream.javadsl.{ Source => JavaSource }
import akka.stream.scaladsl.Keep
import akka.stream.scaladsl.Sink
import io.opentelemetry.api.trace.Span
import io.opentelemetry.context.Context
import io.opentelemetry.context.ContextKey
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class A2aEndpointDescriptorFactorySpec
    extends ScalaTestWithActorTestKit
    with AnyWordSpecLike
    with Matchers
    with LogCapturing {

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
      source: Option[String] = None,
      otelContext: Context = Context.root()): A2aEndpointConstructionContext =
    new A2aEndpointConstructionContext {
      override def telemetryContext: Context = otelContext
      override def openTelemetrySpan: Option[Span] = None
      override def principal: RequestPrincipal =
        new RequestPrincipal(source, service.map(new RequestPrincipalService(_, "my-project", local = true)))
      override def jwt: Option[JwtClaims] = jwtClaims
      override def requestHeaders: HttpRequestHeaders = null
      override def spiffeContext: Option[SpiSpiffeContext] = None
    }

  private def message(contextId: String, text: String = "hello", taskId: Option[String] = None) =
    new A2aEndpointDescriptor.UserMessage("m1", contextId, taskId, Seq(new Part(new TextContent(text))), Map.empty)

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

  private def messageText(context: A2aEndpointConstructionContext, message: A2aEndpointDescriptor.UserMessage): String =
    textOf(claimsDescriptor.instanceFactory(context).sendMessage(message).futureValue.asInstanceOf[AgentMessage].parts)

  private def workingTask(taskId: String, contextId: String): A2aTask = {
    val status = new A2aTask.Status(A2aTask.State.WORKING, util.List.of(), Instant.EPOCH)
    A2aTask.of(taskId, contextId, status)
  }

  private val StartedAt = Instant.parse("2026-01-02T03:04:05Z")

  private def status(state: A2aTask.State, text: String, seconds: Long = 0): A2aTask.Status =
    new A2aTask.Status(state, util.List.of(A2aPart.text(text)), StartedAt.plusSeconds(seconds))

  private def statusUpdate(state: A2aTask.State, text: String, seconds: Long): A2aTaskUpdate =
    A2aTaskUpdate.status(status(state, text, seconds))

  private def artifact(id: String, text: String): A2aTask.Artifact =
    new A2aTask.Artifact(id, Optional.of("report"), util.List.of(A2aPart.text(text)))

  private def task(status: A2aTask.Status, artifacts: A2aTask.Artifact*): A2aTask =
    new A2aTask("t1", "ctx-1", status, artifacts.asJava, util.Map.of())

  private def updatesOf(updates: A2aTaskUpdate*): JavaSource[A2aTaskUpdate, NotUsed] =
    JavaSource.from(updates.asJava)

  private def streamingDescriptor(
      read: () => Optional[A2aTask],
      updates: () => JavaSource[A2aTaskUpdate, NotUsed]): A2aEndpointDescriptor =
    A2aEndpointDescriptorFactory(
      classOf[TestA2aEndpoints.StreamingEndpoint],
      (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
        new TestA2aEndpoints.StreamingEndpoint {
          override def getTask(taskId: String): Optional[A2aTask] = read()
          override def taskUpdates(taskId: String): JavaSource[A2aTaskUpdate, NotUsed] = updates()
        })

  /** Subscribes to a task of an endpoint that returns `reads` from the calls of getTask, in order. */
  private def subscribe(reads: Option[A2aTask]*)(
      updates: => JavaSource[A2aTaskUpdate, NotUsed]): SubscribeToTaskResponse = {
    val remainingReads = reads.iterator
    streamingDescriptor(() => remainingReads.next().toJava, () => updates)
      .instanceFactory(context())
      .subscribeToTask("t1")
      .futureValue
  }

  private def subscribeToRunningTask(reads: Option[A2aTask]*)(
      updates: => JavaSource[A2aTaskUpdate, NotUsed]): TaskStream =
    subscribe(reads: _*)(updates).asInstanceOf[TaskStream]

  private def eventsOf(reads: Option[A2aTask]*)(updates: => JavaSource[A2aTaskUpdate, NotUsed]): Seq[String] =
    subscribeToRunningTask(reads: _*)(updates).events.runWith(Sink.seq).futureValue.map(summary)

  /** The events of a running task before the stream fails, and the failure. */
  private def failedEventsOf(updates: => JavaSource[A2aTaskUpdate, NotUsed]): (Seq[String], Throwable) = {
    val working = task(status(A2aTask.State.WORKING, "started"))
    val events = new ConcurrentLinkedQueue[String]()
    val failure = subscribeToRunningTask(Some(working), Some(working))(updates).events
      .runForeach(event => events.add(summary(event)))
      .failed
      .futureValue
    (events.asScala.toSeq, failure)
  }

  private def cancelingDescriptor(
      read: () => Optional[A2aTask],
      cancel: () => Optional[A2aTask]): A2aEndpointDescriptor =
    A2aEndpointDescriptorFactory(
      classOf[TestA2aEndpoints.CancelingEndpoint],
      (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
        new TestA2aEndpoints.CancelingEndpoint {
          override def getTask(taskId: String): Optional[A2aTask] = read()
          override def cancelTask(taskId: String): Optional[A2aTask] = cancel()
        })

  private def cancelTask(
      descriptor: A2aEndpointDescriptor,
      requestedBy: A2aEndpointConstructionContext = context()): Future[CancelTaskResponse] =
    descriptor.instanceFactory(requestedBy).cancelTask(new CancelTaskRequest("t1", Map.empty))

  private def summary(event: TaskEvent): String = event match {
    case current: CurrentTask =>
      val artifacts = current.task.artifacts.map(artifact => s", artifact ${artifact.id}").mkString
      s"task ${current.task.status.state}: ${textOf(current.task.status.messageParts)}$artifacts"
    case update: TaskStatusUpdate =>
      s"${update.status.state}: ${textOf(update.status.messageParts)}"
    case update: TaskArtifactUpdate =>
      val kind = if (!update.append && update.lastChunk) "complete" else "chunk"
      s"artifact ${update.artifact.id}: ${textOf(update.artifact.parts)}, $kind"
  }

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
      val text = messageText(context(jwt), message("ctx-1"))
      text should include("context=ctx-1")
      text should include("text=hello")
    }

    "give the endpoint the task id of the message" in {
      def taskIdInOnMessage(taskId: Option[String]): Optional[String] = {
        var received: Option[A2aUserMessage] = None
        val descriptor = A2aEndpointDescriptorFactory(
          classOf[TestA2aEndpoints.RootEndpoint],
          (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
            new TestA2aEndpoints.RootEndpoint {
              override def onMessage(message: A2aUserMessage): A2aAgentMessage = {
                received = Some(message)
                A2aAgentMessage.text("ok")
              }
            })

        descriptor.instanceFactory(context()).sendMessage(message("ctx-1", taskId = taskId)).futureValue
        received.get.taskId()
      }

      taskIdInOnMessage(Some("t1")) shouldBe Optional.of("t1")
      taskIdInOnMessage(None) shouldBe Optional.empty()
    }

    "scope the session by caller and context id" in {
      def session(jwt: Map[String, String], contextId: String) =
        messageText(context(Some(claims(jwt))), message(contextId)).split(",").head

      val alice = Map("iss" -> "https://issuer.example.com", "sub" -> "alice")
      val bob = Map("iss" -> "https://issuer.example.com", "sub" -> "bob")
      val aliceOtherIssuer = Map("iss" -> "https://other.example.com", "sub" -> "alice")

      session(alice, "ctx-1") shouldBe session(alice, "ctx-1")
      session(alice, "ctx-1") should not be session(alice, "ctx-2")
      session(alice, "ctx-1") should not be session(bob, "ctx-1")
      session(alice, "ctx-1") should not be session(aliceOtherIssuer, "ctx-1")
    }

    "scope the session of a calling service by its name" in {
      def session(service: String) = messageText(context(service = Some(service)), message("ctx-1")).split(",").head
      session("billing") shouldBe session("billing")
      session("billing") should not be session("shipping")
    }

    "not mix up callers whose issuer and subject share colons" in {
      def call(iss: String, sub: String) =
        A2aEndpointDescriptorFactory.callContext(context(Some(claims(Map("iss" -> iss, "sub" -> sub)))), Some("ctx-1"))

      val first = call("urn:acme", "eu:alice")
      val second = call("urn:acme:eu", "alice")
      first.callerId should not be second.callerId
      first.sessionId should not be second.sessionId
    }

    "identify a call from the service itself" in {
      def call() = A2aEndpointDescriptorFactory.callContext(context(source = Some("self")), Some("ctx-1"))
      call().callerId shouldBe Some("self")
      call().sessionId shouldBe call().sessionId
    }

    "give an anonymous caller a new session for each request" in {
      def session() = messageText(context(), message("ctx-1")).split(",").head
      session() should not be session()
    }

    "convert structured parts and metadata in both directions" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) => {
          new TestA2aEndpoints.RootEndpoint {
            override def onMessage(message: A2aUserMessage): akka.javasdk.a2a.A2aAgentMessage = {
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
              akka.javasdk.a2a.A2aAgentMessage.of(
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
        A2aEndpointDescriptorFactory.callContext(
          context(Some(claims(Map("iss" -> "i", "sub" -> sub)))),
          Some(contextId))

      val first = call("X", "Y\u0000Z")
      val second = call("X\u0000Y", "Z")
      first.callerId should not be second.callerId
      first.sessionId should not be second.sessionId
    }

    "identify a caller by the JWT before the calling service" in {
      val call = A2aEndpointDescriptorFactory.callContext(
        context(Some(claims(Map("iss" -> "i", "sub" -> "alice"))), service = Some("billing")),
        Some("ctx-1"))
      call.callerId shouldBe Some("jwt:i:alice")
    }

    "name the caller by the kind of identity" in {
      def callerId(ctx: A2aEndpointConstructionContext) =
        A2aEndpointDescriptorFactory.callContext(ctx, Some("ctx-1")).callerId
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
            override def onMessage(message: A2aUserMessage): akka.javasdk.a2a.A2aAgentMessage = {
              message.parts().get(0).content() shouldBe new akka.javasdk.a2a.A2aPart.Content.Raw("aGVsbG8=")
              akka.javasdk.a2a.A2aAgentMessage.of(akka.javasdk.a2a.A2aPart.raw("d29ybGQ=").withFilename("w.txt"))
            }
          })
      val input =
        new A2aEndpointDescriptor.UserMessage("m1", "ctx-1", None, Seq(new Part(new RawContent("aGVsbG8="))), Map.empty)
      val response = descriptor.instanceFactory(context()).sendMessage(input).futureValue.asInstanceOf[AgentMessage]
      response.parts.head.content.asInstanceOf[RawContent].base64 shouldBe "d29ybGQ="
      response.parts.head.filename shouldBe Some("w.txt")
    }

    "take the text of the text parts of a message with other parts" in {
      val message = new A2aUserMessage(
        "m1",
        "ctx-1",
        Optional.empty(),
        java.util.List.of(
          akka.javasdk.a2a.A2aPart.text("one"),
          akka.javasdk.a2a.A2aPart.data(java.util.Map.of("a", Integer.valueOf(1))),
          akka.javasdk.a2a.A2aPart.url("https://x/f.txt"),
          akka.javasdk.a2a.A2aPart.raw("aGVsbG8="),
          akka.javasdk.a2a.A2aPart.text("two")),
        java.util.Map.of())
      message.text() shouldBe "one\ntwo"
    }

    "reject null in a user message" in {
      val noTask = Optional.empty[String]()
      val parts = util.List.of(A2aPart.text("a"))
      val metadata = util.Map.of[String, Object]()
      def nullField(create: => Any): String = intercept[NullPointerException](create).getMessage

      nullField(new A2aUserMessage(null, "ctx-1", noTask, parts, metadata)) shouldBe "messageId"
      nullField(new A2aUserMessage("m1", null, noTask, parts, metadata)) shouldBe "contextId"
      nullField(new A2aUserMessage("m1", "ctx-1", null, parts, metadata)) shouldBe "taskId"
      nullField(new A2aUserMessage("m1", "ctx-1", noTask, null, metadata)) shouldBe "parts"
      nullField(new A2aUserMessage("m1", "ctx-1", noTask, parts, null)) shouldBe "metadata"
    }

    "reject null in a part and in an agent message" in {
      intercept[NullPointerException](akka.javasdk.a2a.A2aAgentMessage.text(null))
      intercept[NullPointerException](akka.javasdk.a2a.A2aPart.url(null))
      intercept[NullPointerException](akka.javasdk.a2a.A2aPart.raw(null))
      intercept[NullPointerException](akka.javasdk.a2a.A2aPart.text("a").withMetadata(null))
      intercept[NullPointerException](akka.javasdk.a2a.A2aAgentMessage.text("a").withMetadata(null))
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

    "fail for an endpoint that overrides taskUpdates but not getTask" in {
      val exception = intercept[ValidationException] {
        A2aEndpointDescriptorFactory(
          classOf[TestA2aEndpoints.UpdatesWithoutGetTaskEndpoint],
          (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
            new TestA2aEndpoints.UpdatesWithoutGetTaskEndpoint)
      }
      exception.getMessage should include(classOf[TestA2aEndpoints.UpdatesWithoutGetTaskEndpoint].getName)
      exception.getMessage should include("must override getTask")
    }

    "fail when the endpoint returns a message with content of an unknown kind" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
          new TestA2aEndpoints.RootEndpoint {
            override def onMessage(message: A2aUserMessage): akka.javasdk.a2a.A2aAgentMessage =
              akka.javasdk.a2a.A2aAgentMessage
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

    "convert a task returned from onMessage" in {
      val response = taskDescriptor.instanceFactory(context()).sendMessage(message("ctx-2")).futureValue

      val task = response.asInstanceOf[Task]
      (task.id, task.contextId, task.metadata) shouldBe (("t1", "ctx-2", Map("k" -> "v")))
      task.status.state shouldBe TaskState.Working
      textOf(task.status.messageParts) shouldBe "status text"
      task.status.timestamp shouldBe TestA2aEndpoints.TaskEndpoint.STATUS_TIMESTAMP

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
        val status = new A2aTask.Status(state, util.List.of(), Instant.EPOCH)
        val descriptor = A2aEndpointDescriptorFactory(
          classOf[TestA2aEndpoints.RootEndpoint],
          (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
            new TestA2aEndpoints.RootEndpoint {
              override def getTask(taskId: String): Optional[A2aTask] =
                Optional.of(A2aTask.of(taskId, "ctx-1", status))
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

    "fail when getTask returns a task with another id" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
          new TestA2aEndpoints.RootEndpoint {
            override def getTask(taskId: String): Optional[A2aTask] = Optional.of(workingTask("t2", "ctx-1"))
          })

      val exception = descriptor.instanceFactory(context()).getTask("t1").failed.futureValue
      exception shouldBe an[IllegalStateException]
      exception.getMessage should include(classOf[TestA2aEndpoints.RootEndpoint].getName)
      exception.getMessage should include("[t1]")
      exception.getMessage should include("[t2]")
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

    "run getTask with the telemetry context of the request" in {
      val requestContext = Context.root().`with`(ContextKey.named[String]("request"), "r1")
      var contextInGetTask: Option[Context] = None
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.RootEndpoint],
        (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
          new TestA2aEndpoints.RootEndpoint {
            override def getTask(taskId: String): Optional[A2aTask] = {
              contextInGetTask = Some(Context.current())
              Optional.empty()
            }
          })

      descriptor.instanceFactory(context(otelContext = requestContext)).getTask("t1").futureValue shouldBe None
      contextInGetTask shouldBe Some(requestContext)
    }

    "create a task with the factory and the with methods" in {
      val status = new A2aTask.Status(A2aTask.State.COMPLETED, util.List.of(), Instant.EPOCH)
      val artifacts =
        util.List.of(new A2aTask.Artifact("a1", Optional.of("report"), util.List.of(A2aPart.text("a"))))
      val metadata = util.Map.of[String, Object]("k", "v")

      val task = A2aTask.of("t1", "ctx-1", status)
      task shouldBe new A2aTask("t1", "ctx-1", status, util.List.of(), util.Map.of())

      val fullTask = new A2aTask("t1", "ctx-1", status, artifacts, metadata)
      task.withArtifacts(artifacts).withMetadata(metadata) shouldBe fullTask
      task.withMetadata(metadata).withArtifacts(artifacts) shouldBe fullTask
    }

    "reject a task without an id" in {
      val status = new A2aTask.Status(A2aTask.State.WORKING, util.List.of(), Instant.EPOCH)
      val exception = intercept[NullPointerException] {
        A2aTask.of(null, "ctx-1", status)
      }
      exception.getMessage should include("taskId")
    }

    "reject a task with a blank id" in {
      val exception = intercept[IllegalArgumentException](workingTask(" ", "ctx-1"))
      exception.getMessage shouldBe "[taskId] must not be blank"
    }

    "reject a task without a context id" in {
      val exception = intercept[NullPointerException](workingTask("t1", null))
      exception.getMessage shouldBe "contextId"
    }

    "reject a task with an empty context id" in {
      val exception = intercept[IllegalArgumentException](workingTask("t1", ""))
      exception.getMessage shouldBe "[contextId] must not be empty"
    }

    "accept a task with a context id that has only spaces" in {
      workingTask("t1", "  ").contextId() shouldBe "  "
    }

    "reject a task with null artifacts" in {
      val exception = intercept[NullPointerException](workingTask("t1", "ctx-1").withArtifacts(null))
      exception.getMessage shouldBe "artifacts"
    }

    "reject an artifact with a blank id" in {
      val exception = intercept[IllegalArgumentException] {
        new A2aTask.Artifact(" ", Optional.empty(), util.List.of(A2aPart.text("a")))
      }
      exception.getMessage shouldBe "[artifactId] must not be blank"
    }

    "reject an artifact without parts" in {
      val exception = intercept[IllegalArgumentException] {
        new A2aTask.Artifact("a1", Optional.empty(), util.List.of())
      }
      exception.getMessage shouldBe "[parts] must not be empty"
    }

    "reject a task status without a timestamp" in {
      val exception = intercept[NullPointerException] {
        new A2aTask.Status(A2aTask.State.WORKING, util.List.of(), null)
      }
      exception.getMessage should include("timestamp")
    }
  }

  "A subscription to a task" should {

    "be listed in the card of an endpoint with task updates" in {
      def streaming[T <: AbstractA2aEndpoint](endpointClass: Class[T]): Boolean =
        A2aEndpointDescriptorFactory(
          endpointClass,
          (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
            endpointClass.getConstructor().newInstance()).card.streaming

      streaming(classOf[TestA2aEndpoints.StreamingEndpoint]) shouldBe true
      streaming(classOf[TestA2aEndpoints.InheritedStreamingEndpoint]) shouldBe true
      streaming(classOf[TestA2aEndpoints.TaskEndpoint]) shouldBe false
    }

    "not be supported without task updates" in {
      taskDescriptor.instanceFactory(context()).subscribeToTask("t1").futureValue shouldBe
      SubscribeToTaskResponse.NotSupported
    }

    "not find an unknown task" in {
      subscribe(None)(updatesOf()) shouldBe SubscribeToTaskResponse.NotFound
    }

    "fail when getTask returns null" in {
      val failure = streamingDescriptor(() => null, () => updatesOf())
        .instanceFactory(context())
        .subscribeToTask("t1")
        .failed
        .futureValue

      failure shouldBe an[IllegalStateException]
    }

    "convert the task and its updates" in {
      val working = task(status(A2aTask.State.WORKING, "started"), artifact("a1", "known"))
      val chunk = new A2aTaskUpdate.ArtifactUpdate(artifact("a2", "chunk"), true, false, util.Map.of("k", "artifact"))
      val completed =
        new A2aTaskUpdate.StatusUpdate(status(A2aTask.State.COMPLETED, "done", 1), util.Map.of("k", "status"))

      val stream = subscribeToRunningTask(Some(working), Some(working))(updatesOf(chunk, completed))
      val events = stream.events.runWith(Sink.seq).futureValue
      events should have size 3

      val currentTask = events.head.asInstanceOf[CurrentTask].task
      (currentTask.id, currentTask.contextId) shouldBe (("t1", "ctx-1"))
      currentTask.status.state shouldBe TaskState.Working
      textOf(currentTask.artifacts.head.parts) shouldBe "known"

      val artifactUpdate = events(1).asInstanceOf[TaskArtifactUpdate]
      (artifactUpdate.artifact.id, artifactUpdate.artifact.name) shouldBe (("a2", Some("report")))
      textOf(artifactUpdate.artifact.parts) shouldBe "chunk"
      (artifactUpdate.append, artifactUpdate.lastChunk) shouldBe ((true, false))
      artifactUpdate.metadata shouldBe Map("k" -> "artifact")

      val statusUpdate = events(2).asInstanceOf[TaskStatusUpdate]
      statusUpdate.status.state shouldBe TaskState.Completed
      textOf(statusUpdate.status.messageParts) shouldBe "done"
      statusUpdate.status.timestamp shouldBe StartedAt.plusSeconds(1)
      statusUpdate.metadata shouldBe Map("k" -> "status")
    }

    "start the updates before it reads the current task" in {
      val calls = new ConcurrentLinkedQueue[String]()
      val working = task(status(A2aTask.State.WORKING, "started"))

      val descriptor = streamingDescriptor(
        () => {
          calls.add("getTask")
          Optional.of(working)
        },
        () =>
          updatesOf().mapMaterializedValue { materialized =>
            calls.add("updates started")
            materialized
          })
      val stream =
        descriptor.instanceFactory(context()).subscribeToTask("t1").futureValue.asInstanceOf[TaskStream]
      stream.events.runWith(Sink.seq).futureValue.map(summary) shouldBe Seq("task Working: started")

      calls.asScala.toSeq shouldBe Seq("getTask", "updates started", "getTask")
    }

    "give an ended task without a stream" in {
      val endStates =
        Seq(A2aTask.State.COMPLETED, A2aTask.State.FAILED, A2aTask.State.CANCELED, A2aTask.State.REJECTED)

      endStates.foreach { state =>
        withClue(s"$state: ") {
          val ended = subscribe(Some(task(status(state, "end"))))(updatesOf()).asInstanceOf[TaskEnded]
          textOf(ended.task.status.messageParts) shouldBe "end"
        }
      }
    }

    "stream a submitted task" in {
      val submitted = task(status(A2aTask.State.SUBMITTED, "queued"))

      eventsOf(Some(submitted), Some(submitted))(updatesOf(statusUpdate(A2aTask.State.WORKING, "next", 1))) shouldBe
      Seq("task Submitted: queued", "Working: next")
    }

    "stream a task that waits for the caller" in {
      val waitingStates = Map(
        A2aTask.State.INPUT_REQUIRED -> TaskState.InputRequired,
        A2aTask.State.AUTH_REQUIRED -> TaskState.AuthRequired)

      waitingStates.foreach { case (state, expectedState) =>
        withClue(s"$state: ") {
          val waiting = task(status(state, "waiting"))

          eventsOf(Some(waiting), Some(waiting))(updatesOf(statusUpdate(A2aTask.State.WORKING, "next", 1))) shouldBe
          Seq(s"task $expectedState: waiting", "Working: next")
        }
      }
    }

    "send the task as it is after the updates started" in {
      val working = task(status(A2aTask.State.WORKING, "started"))
      val completed = task(status(A2aTask.State.COMPLETED, "done", 1), artifact("a1", "result"))

      val events = subscribeToRunningTask(Some(working), Some(completed))(JavaSource.never[A2aTaskUpdate]).events

      summary(events.runWith(Sink.head).futureValue) shouldBe "task Completed: done, artifact a1"
    }

    "send all updates in order, also those that the task contains" in {
      val working = task(status(A2aTask.State.WORKING, "started"))
      val changed = task(status(A2aTask.State.WORKING, "half", 5), artifact("a1", "result"))

      eventsOf(Some(working), Some(changed))(
        updatesOf(
          statusUpdate(A2aTask.State.WORKING, "older", 3),
          A2aTaskUpdate.artifact(artifact("a1", "result")),
          statusUpdate(A2aTask.State.WORKING, "half", 5),
          statusUpdate(A2aTask.State.WORKING, "next", 6))) shouldBe
      Seq(
        "task Working: half, artifact a1",
        "Working: older",
        "artifact a1: result, complete",
        "Working: half",
        "Working: next")
    }

    "end without an event when the task is gone after the updates started" in {
      val working = task(status(A2aTask.State.WORKING, "started"))
      val openUpdates =
        updatesOf(statusUpdate(A2aTask.State.WORKING, "next", 1)).concat(JavaSource.never[A2aTaskUpdate])

      eventsOf(Some(working), None)(openUpdates) shouldBe empty
    }

    "not call taskUpdates when the events are cancelled" in {
      val working = task(status(A2aTask.State.WORKING, "started"))
      val called = new AtomicBoolean()

      val events = subscribeToRunningTask(Some(working)) {
        called.set(true)
        updatesOf()
      }.events
      events.watchTermination()(Keep.right).to(Sink.cancelled).run().futureValue

      called.get() shouldBe false
    }

    "fail the events when taskUpdates returns null" in {
      val (events, failure) = failedEventsOf(null)

      events shouldBe Seq("task Working: started")
      failure shouldBe an[IllegalStateException]
      failure.getMessage should include(classOf[TestA2aEndpoints.StreamingEndpoint].getName)
    }

    "fail the events when taskUpdates or its source fails" in {
      val (eventsWhenThrown, thrown) = failedEventsOf(throw new IllegalArgumentException("thrown"))
      eventsWhenThrown shouldBe Seq("task Working: started")
      thrown.getMessage shouldBe "thrown"

      val (eventsWhenFailed, failed) = failedEventsOf(JavaSource.failed(new IllegalArgumentException("failed")))
      eventsWhenFailed shouldBe Seq("task Working: started")
      failed.getMessage shouldBe "failed"
    }

    "have a caller but no context id and no session id in taskUpdates" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.StreamingEndpoint],
        (_: A2aEndpointConstructionContext, call: A2aEndpointDescriptorFactory.CallContext) => {
          val endpoint = new TestA2aEndpoints.StreamingEndpoint {
            override def getTask(taskId: String): Optional[A2aTask] =
              Optional.of(task(status(A2aTask.State.WORKING, "started")))

            override def taskUpdates(taskId: String): JavaSource[A2aTaskUpdate, NotUsed] = {
              requestContext().callerId() shouldBe Optional.of("service:billing")
              intercept[IllegalStateException](requestContext().contextId())
              intercept[IllegalStateException](requestContext().sessionId())
              updatesOf(statusUpdate(A2aTask.State.COMPLETED, "done", 1))
            }
          }
          endpoint._internalSetRequestContext(new TestRequestContext(call))
          endpoint
        })
      val stream = descriptor
        .instanceFactory(context(service = Some("billing")))
        .subscribeToTask("t1")
        .futureValue
        .asInstanceOf[TaskStream]

      stream.events.runWith(Sink.seq).futureValue.map(summary) shouldBe
      Seq("task Working: started", "Completed: done")
    }

    "run getTask and taskUpdates with the telemetry context of the request" in {
      val requestContext = Context.root().`with`(ContextKey.named[String]("request"), "r1")
      val contexts = new ConcurrentLinkedQueue[(String, Context)]()
      val descriptor = streamingDescriptor(
        () => {
          contexts.add("getTask" -> Context.current())
          Optional.of(task(status(A2aTask.State.WORKING, "started")))
        },
        () => {
          contexts.add("taskUpdates" -> Context.current())
          updatesOf()
        })

      val stream = descriptor
        .instanceFactory(context(otelContext = requestContext))
        .subscribeToTask("t1")
        .futureValue
        .asInstanceOf[TaskStream]
      stream.events.runWith(Sink.seq).futureValue.map(summary) shouldBe Seq("task Working: started")

      contexts.asScala.toSeq shouldBe
      Seq("getTask" -> requestContext, "taskUpdates" -> requestContext, "getTask" -> requestContext)
    }

    "be guarded by the check of the owner in getTask" in {
      val updatesCalled = new AtomicBoolean()
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.StreamingEndpoint],
        (_: A2aEndpointConstructionContext, call: A2aEndpointDescriptorFactory.CallContext) => {
          val endpoint = new TestA2aEndpoints.StreamingEndpoint {
            override def getTask(taskId: String): Optional[A2aTask] =
              if (requestContext().callerId() == Optional.of("jwt:my-issuer:alice"))
                Optional.of(task(status(A2aTask.State.WORKING, "started")))
              else Optional.empty()

            override def taskUpdates(taskId: String): JavaSource[A2aTaskUpdate, NotUsed] = {
              updatesCalled.set(true)
              updatesOf(statusUpdate(A2aTask.State.COMPLETED, "done", 1))
            }
          }
          endpoint._internalSetRequestContext(new TestRequestContext(call))
          endpoint
        })
      def handlerFor(subject: String) =
        descriptor.instanceFactory(context(Some(claims(Map("iss" -> "my-issuer", "sub" -> subject)))))

      val other = handlerFor("bob")
      other.getTask("t1").futureValue shouldBe None
      other.subscribeToTask("t1").futureValue shouldBe SubscribeToTaskResponse.NotFound
      updatesCalled.get() shouldBe false

      val owner = handlerFor("alice")
      owner.getTask("t1").futureValue.map(_.id) shouldBe Some("t1")
      val stream = owner.subscribeToTask("t1").futureValue.asInstanceOf[TaskStream]
      stream.events.runWith(Sink.seq).futureValue.map(summary) shouldBe
      Seq("task Working: started", "Completed: done")
      updatesCalled.get() shouldBe true
    }

    "reject null in an update" in {
      val working = status(A2aTask.State.WORKING, "started")
      def nullField(create: => Any): String = intercept[NullPointerException](create).getMessage

      nullField(A2aTaskUpdate.status(null)) shouldBe "status"
      nullField(new A2aTaskUpdate.StatusUpdate(working, null)) shouldBe "metadata"
      nullField(A2aTaskUpdate.artifact(null)) shouldBe "artifact"
      nullField(new A2aTaskUpdate.ArtifactUpdate(artifact("a1", "one"), false, true, null)) shouldBe "metadata"
    }
  }

  "A cancel of a task" should {

    "not be supported when the endpoint does not override cancelTask" in {
      val descriptor =
        A2aEndpointDescriptorFactory[TestA2aEndpoints.TaskEndpoint](
          classOf[TestA2aEndpoints.TaskEndpoint],
          (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
            fail("no endpoint expected"))

      cancelTask(descriptor).futureValue shouldBe CancelTaskResponse.NotSupported
    }

    "not find an unknown task" in {
      val cancelCalled = new AtomicBoolean()
      val descriptor = cancelingDescriptor(
        () => Optional.empty(),
        () => {
          cancelCalled.set(true)
          Optional.empty()
        })

      cancelTask(descriptor).futureValue shouldBe CancelTaskResponse.NotFound
      cancelCalled.get() shouldBe false
    }

    "be guarded by the check of the owner in getTask" in {
      val cancelCalled = new AtomicBoolean()
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.CancelingEndpoint],
        (_: A2aEndpointConstructionContext, call: A2aEndpointDescriptorFactory.CallContext) => {
          val endpoint = new TestA2aEndpoints.CancelingEndpoint {
            override def getTask(taskId: String): Optional[A2aTask] =
              if (requestContext().callerId() == Optional.of("jwt:my-issuer:alice"))
                Optional.of(task(status(A2aTask.State.WORKING, "started")))
              else Optional.empty()

            override def cancelTask(taskId: String): Optional[A2aTask] = {
              cancelCalled.set(true)
              Optional.of(task(status(A2aTask.State.CANCELED, "canceled", 1)))
            }
          }
          endpoint._internalSetRequestContext(new TestRequestContext(call))
          endpoint
        })
      def cancelAs(subject: String): CancelTaskResponse =
        cancelTask(descriptor, context(Some(claims(Map("iss" -> "my-issuer", "sub" -> subject))))).futureValue

      cancelAs("bob") shouldBe CancelTaskResponse.NotFound
      cancelCalled.get() shouldBe false

      cancelAs("alice").asInstanceOf[Canceled].task.status.state shouldBe TaskState.Canceled
      cancelCalled.get() shouldBe true
    }

    "not be possible for an ended task" in {
      val endStates =
        Seq(A2aTask.State.COMPLETED, A2aTask.State.FAILED, A2aTask.State.CANCELED, A2aTask.State.REJECTED)

      endStates.foreach { state =>
        withClue(s"$state: ") {
          val cancelCalled = new AtomicBoolean()
          val ended = task(status(state, "end"))
          val descriptor = cancelingDescriptor(
            () => Optional.of(ended),
            () => {
              cancelCalled.set(true)
              Optional.of(ended)
            })

          cancelTask(descriptor).futureValue shouldBe CancelTaskResponse.NotCancelable
          cancelCalled.get() shouldBe false
        }
      }
    }

    "not be possible when cancelTask returns empty" in {
      val working = task(status(A2aTask.State.WORKING, "started"))
      val descriptor = cancelingDescriptor(() => Optional.of(working), () => Optional.empty())

      cancelTask(descriptor).futureValue shouldBe CancelTaskResponse.NotCancelable
    }

    "convert the task that cancelTask returns" in {
      val openStates =
        Seq(A2aTask.State.SUBMITTED, A2aTask.State.WORKING, A2aTask.State.INPUT_REQUIRED, A2aTask.State.AUTH_REQUIRED)
      val canceled = task(status(A2aTask.State.CANCELED, "canceled", 1), artifact("a1", "partial"))
        .withMetadata(util.Map.of("k", "v"))

      openStates.foreach { state =>
        withClue(s"$state: ") {
          val open = task(status(state, "open"))
          val descriptor = cancelingDescriptor(() => Optional.of(open), () => Optional.of(canceled))

          val result = cancelTask(descriptor).futureValue.asInstanceOf[Canceled].task
          (result.id, result.contextId, result.metadata) shouldBe (("t1", "ctx-1", Map("k" -> "v")))
          result.status.state shouldBe TaskState.Canceled
          textOf(result.status.messageParts) shouldBe "canceled"
          result.status.timestamp shouldBe StartedAt.plusSeconds(1)
          textOf(result.artifacts.head.parts) shouldBe "partial"
        }
      }
    }

    "fail when cancelTask returns null" in {
      val working = task(status(A2aTask.State.WORKING, "started"))
      val descriptor = cancelingDescriptor(() => Optional.of(working), () => null)

      val failure = cancelTask(descriptor).failed.futureValue
      failure shouldBe an[IllegalStateException]
      failure.getMessage should include(classOf[TestA2aEndpoints.CancelingEndpoint].getName)
      failure.getMessage should include("null from cancelTask")
    }

    "fail when cancelTask returns a task with another id" in {
      val working = task(status(A2aTask.State.WORKING, "started"))
      val descriptor = cancelingDescriptor(() => Optional.of(working), () => Optional.of(workingTask("t2", "ctx-1")))

      val failure = cancelTask(descriptor).failed.futureValue
      failure shouldBe an[IllegalStateException]
      failure.getMessage should include(classOf[TestA2aEndpoints.CancelingEndpoint].getName)
      failure.getMessage should include("from cancelTask")
      failure.getMessage should include("[t1]")
      failure.getMessage should include("[t2]")
    }

    "have a caller but no context id and no session id in cancelTask" in {
      val descriptor = A2aEndpointDescriptorFactory(
        classOf[TestA2aEndpoints.CancelingEndpoint],
        (_: A2aEndpointConstructionContext, call: A2aEndpointDescriptorFactory.CallContext) => {
          val endpoint = new TestA2aEndpoints.CancelingEndpoint {
            override def getTask(taskId: String): Optional[A2aTask] =
              Optional.of(task(status(A2aTask.State.WORKING, "started")))

            override def cancelTask(taskId: String): Optional[A2aTask] = {
              requestContext().callerId() shouldBe Optional.of("service:billing")
              intercept[IllegalStateException](requestContext().contextId())
              intercept[IllegalStateException](requestContext().sessionId())
              Optional.of(task(status(A2aTask.State.CANCELED, "canceled", 1)))
            }
          }
          endpoint._internalSetRequestContext(new TestRequestContext(call))
          endpoint
        })

      cancelTask(descriptor, context(service = Some("billing"))).futureValue shouldBe a[Canceled]
    }

    "run getTask and cancelTask with the telemetry context of the request" in {
      val requestContext = Context.root().`with`(ContextKey.named[String]("request"), "r1")
      val contexts = new ConcurrentLinkedQueue[(String, Context)]()
      val descriptor = cancelingDescriptor(
        () => {
          contexts.add("getTask" -> Context.current())
          Optional.of(task(status(A2aTask.State.WORKING, "started")))
        },
        () => {
          contexts.add("cancelTask" -> Context.current())
          Optional.of(task(status(A2aTask.State.CANCELED, "canceled", 1)))
        })

      cancelTask(descriptor, context(otelContext = requestContext)).futureValue shouldBe a[Canceled]
      contexts.asScala.toSeq shouldBe Seq("getTask" -> requestContext, "cancelTask" -> requestContext)
    }

    "fail at startup for an endpoint that overrides cancelTask but not getTask" in {
      val exception = intercept[ValidationException] {
        A2aEndpointDescriptorFactory(
          classOf[TestA2aEndpoints.CancelWithoutGetTaskEndpoint],
          (_: A2aEndpointConstructionContext, _: A2aEndpointDescriptorFactory.CallContext) =>
            new TestA2aEndpoints.CancelWithoutGetTaskEndpoint)
      }
      exception.getMessage should include(classOf[TestA2aEndpoints.CancelWithoutGetTaskEndpoint].getName)
      exception.getMessage should include("overrides cancelTask but not getTask, it must override getTask too")
    }
  }
}
