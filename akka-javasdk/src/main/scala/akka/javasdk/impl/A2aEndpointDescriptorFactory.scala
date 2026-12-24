/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import akka.NotUsed
import akka.annotation.InternalApi
import akka.javasdk.a2a.A2aAgentMessage
import akka.javasdk.a2a.A2aPart
import akka.javasdk.a2a.A2aResponse
import akka.javasdk.a2a.A2aTask
import akka.javasdk.a2a.A2aTaskUpdate
import akka.javasdk.a2a.A2aUserMessage
import akka.javasdk.a2a.AbstractA2aEndpoint
import akka.javasdk.annotations.Acl
import akka.javasdk.annotations.JWT
import akka.javasdk.annotations.a2a.A2aEndpoint
import akka.javasdk.impl.AclDescriptorFactory.deriveAclOptions
import akka.javasdk.impl.JwtDescriptorFactory.deriveJWTOptions
import akka.javasdk.impl.telemetry.Telemetry
import akka.runtime.sdk.spi.A2aEndpointConstructionContext
import akka.runtime.sdk.spi.A2aEndpointDescriptor
import akka.runtime.sdk.spi.A2aEndpointDescriptor.AgentMessage
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Artifact
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Card
import akka.runtime.sdk.spi.A2aEndpointDescriptor.DataContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.PartContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Provider
import akka.runtime.sdk.spi.A2aEndpointDescriptor.RawContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Response
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Skill
import akka.runtime.sdk.spi.A2aEndpointDescriptor.SubscribeToTaskResponse
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Task
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskArtifactUpdate
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskEvent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskState
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskStatus
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TaskStatusUpdate
import akka.runtime.sdk.spi.A2aEndpointDescriptor.TextContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.UrlContent
import akka.runtime.sdk.spi.A2aEndpointDescriptor.UserMessage
import akka.runtime.sdk.spi.A2aEndpointHandler
import akka.runtime.sdk.spi.ComponentOptions
import akka.stream.scaladsl.Source

/**
 * INTERNAL API
 */
@InternalApi
object A2aEndpointDescriptorFactory {

  /** What the SDK derives from the call for the request context of the endpoint. */
  final case class CallContext(callerId: Option[String], contextId: Option[String], sessionId: Option[String]) {
    def requireContextId(): String =
      contextId.getOrElse(throw new IllegalStateException("The context id is only available from onMessage."))

    def requireSessionId(): String =
      sessionId.getOrElse(throw new IllegalStateException("The session id is only available from onMessage."))
  }

  def callContext(context: A2aEndpointConstructionContext, contextId: Option[String]): CallContext = {
    val callerId = context.jwt
      .flatMap { claims =>
        claims
          .getStringClaim("sub")
          .map(subject => s"jwt:${escape(claims.getStringClaim("iss").getOrElse(""))}:${escape(subject)}")
      }
      .orElse(
        context.principal.callerService.filter(_.local).map(_.service).map(service => s"service:${escape(service)}"))
      .orElse(if (context.principal.source.contains("self")) Some("self") else None)
    // The caller picks the context id, so only a caller with an identity can have a session that lasts.
    val sessionId = contextId.map { conversation =>
      callerId match {
        case Some(id) => sessionIdFor(id, conversation)
        case None     => UUID.randomUUID().toString
      }
    }
    CallContext(callerId, contextId, sessionId)
  }

  // ':' separates the parts of a caller id and NUL separates the caller id from the context id, so
  // they must not appear inside a part
  private def escape(part: String): String =
    part.replace("%", "%25").replace(":", "%3A").replace("\u0000", "%00")

  private[impl] def sessionIdFor(callerId: String, contextId: String): String = {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(callerId.getBytes(StandardCharsets.UTF_8))
    digest.update(0.toByte)
    digest.update(contextId.getBytes(StandardCharsets.UTF_8))
    digest.digest().take(16).map(b => f"${b & 0xff}%02x").mkString
  }

  def apply[T <: AbstractA2aEndpoint](
      endpointClass: Class[T],
      instanceFactory: (A2aEndpointConstructionContext, CallContext) => T)(implicit
      sdkExecutor: ExecutionContext): A2aEndpointDescriptor = {

    val annotation = endpointClass.getAnnotation(classOf[A2aEndpoint])

    endpointClass.getDeclaredMethods.foreach { method =>
      if (method.getAnnotation(classOf[Acl]) != null || method.getAnnotation(classOf[JWT]) != null)
        throw ValidationException(
          s"A2A endpoints do not support @Acl or @JWT on methods, found on [${endpointClass.getName}.${method.getName}]. Only the class level annotations are supported.")
    }

    val skills = annotation.skills().toSeq.map { skill =>
      new Skill(skill.id(), skill.name(), skill.description(), skill.tags().toSeq, skill.examples().toSeq)
    }
    val duplicateSkillIds = skills.groupBy(_.id).collect { case (id, same) if same.size > 1 => id }
    if (duplicateSkillIds.nonEmpty)
      throw ValidationException(
        s"A2A skills with duplicated ids exist in ${endpointClass.getName}: [${duplicateSkillIds.mkString(", ")}], make sure that each skill has a unique id")

    if (annotation.providerOrganization().isBlank != annotation.providerUrl().isBlank)
      throw ValidationException(
        s"@A2aEndpoint on ${endpointClass.getName} must set both providerOrganization and providerUrl, or neither")

    val provider =
      if (annotation.providerOrganization().isBlank) None
      else Some(new Provider(annotation.providerOrganization(), annotation.providerUrl()))

    def handle(context: A2aEndpointConstructionContext, message: UserMessage): Future[Response] =
      Future {
        val call = callContext(context, Some(message.contextId))
        Telemetry.withCurrentContext(Option(context.telemetryContext)) {
          val response = instanceFactory(context, call).onMessage(toSdkUserMessage(message))
          if (response == null)
            throw new IllegalStateException(
              s"A2A endpoint [${endpointClass.getName}] returned null from onMessage, it must return a message or a task")
          toSpiResponse(response)
        }
      }

    val streaming =
      endpointClass.getMethod("taskUpdates", classOf[String]).getDeclaringClass != classOf[AbstractA2aEndpoint]

    def run[R](context: A2aEndpointConstructionContext)(userCode: => R): Future[R] =
      Future(Telemetry.withCurrentContext(Option(context.telemetryContext))(userCode))

    def taskEndpoint(context: A2aEndpointConstructionContext): T =
      instanceFactory(context, callContext(context, None))

    def readTask(endpoint: T, taskId: String): Option[A2aTask] = {
      val task = endpoint.getTask(taskId)
      if (task == null)
        throw new IllegalStateException(
          s"A2A endpoint [${endpointClass.getName}] returned null from getTask, it must return an Optional")

      task.toScala.map { found =>
        if (found.taskId() != taskId)
          throw new IllegalStateException(
            s"A2A endpoint [${endpointClass.getName}] returned a task with id [${found.taskId()}] from getTask, it must return the task with the requested id [$taskId]")
        found
      }
    }

    def taskUpdates(endpoint: T, taskId: String): Source[A2aTaskUpdate, NotUsed] = {
      val updates = endpoint.taskUpdates(taskId)
      if (updates == null)
        throw new IllegalStateException(
          s"A2A endpoint [${endpointClass.getName}] returned null from taskUpdates, it must return a Source")
      updates.asScala
    }

    def subscribe(context: A2aEndpointConstructionContext, taskId: String): Future[SubscribeToTaskResponse] =
      run(context) {
        val endpoint = taskEndpoint(context)
        readTask(endpoint, taskId) match {
          case Some(task) =>
            val changes = TaskChanges.source(
              task,
              taskUpdates = () => run(context)(taskUpdates(endpoint, taskId)),
              readTask = () => run(context)(readTask(endpoint, taskId)))
            new SubscribeToTaskResponse.Subscribed(toSpiTask(task), changes.map(toSpiTaskEvent))
          case None =>
            SubscribeToTaskResponse.NotFound
        }
      }

    new A2aEndpointDescriptor(
      endpointPath = annotation.path(),
      implementationName = endpointClass.getName,
      componentOptions = new ComponentOptions(
        deriveAclOptions(Option(endpointClass.getAnnotation(classOf[Acl]))),
        deriveJWTOptions(Option(endpointClass.getAnnotation(classOf[JWT])), endpointClass.getCanonicalName)),
      card = new Card(annotation.name(), annotation.description(), annotation.version(), provider, skills, streaming),
      instanceFactory = context =>
        new A2aEndpointHandler {
          override def sendMessage(message: UserMessage): Future[Response] = handle(context, message)

          override def getTask(taskId: String): Future[Option[Task]] =
            run(context)(readTask(taskEndpoint(context), taskId).map(toSpiTask))

          override def subscribeToTask(taskId: String): Future[SubscribeToTaskResponse] =
            if (streaming) subscribe(context, taskId)
            else Future.successful(SubscribeToTaskResponse.NotSupported)
        },
      provided = false)
  }

  private def toSdkUserMessage(message: UserMessage): A2aUserMessage =
    new A2aUserMessage(
      message.messageId,
      message.contextId,
      message.parts.map(toSdkPart).asJava,
      toJavaMap(message.metadata))

  private def toSdkPart(part: A2aEndpointDescriptor.Part): A2aPart = {
    val content = part.content match {
      case text: TextContent => new A2aPart.Content.Text(text.text)
      case data: DataContent => new A2aPart.Content.Data(toJava(data.value))
      case url: UrlContent   => new A2aPart.Content.Url(url.url)
      case raw: RawContent   => new A2aPart.Content.Raw(raw.base64)
      case other             => new A2aPart.Content.Unknown(other.getClass.getSimpleName)
    }
    new A2aPart(content, part.mediaType.toJava, part.filename.toJava, toJavaMap(part.metadata))
  }

  // JSON values from the runtime are Scala maps and sequences
  private def toJava(value: Any): AnyRef = value match {
    case map: scala.collection.Map[_, _] =>
      val result = new java.util.LinkedHashMap[String, AnyRef]()
      map.foreach { case (key, v) => result.put(key.toString, toJava(v)) }
      result
    case seq: scala.collection.Iterable[_] =>
      val result = new java.util.ArrayList[AnyRef]()
      seq.foreach(v => result.add(toJava(v)))
      result
    case other => other.asInstanceOf[AnyRef]
  }

  private def toJavaMap(map: Map[String, Any]): java.util.Map[String, Object] =
    toJava(map).asInstanceOf[java.util.Map[String, Object]]

  private def toScalaMap(map: java.util.Map[String, Object]): Map[String, Any] =
    toScala(map).asInstanceOf[Map[String, Any]]

  private def toScala(value: Any): Any = value match {
    case map: java.util.Map[_, _]      => map.asScala.map { case (key, v) => key.toString -> toScala(v) }.toMap
    case list: java.util.Collection[_] => list.asScala.map(toScala).toVector
    case other                         => other
  }

  private def toSpiResponse(response: A2aResponse): Response = response match {
    case message: A2aAgentMessage => toSpiAgentMessage(message)
    case task: A2aTask            => toSpiTask(task)
  }

  private def toSpiAgentMessage(message: A2aAgentMessage): AgentMessage =
    new AgentMessage(toSpiParts(message.parts()), toScalaMap(message.metadata()))

  private def toSpiTask(task: A2aTask): Task =
    new Task(
      task.taskId(),
      task.contextId(),
      toSpiStatus(task.status()),
      task.artifacts().asScala.toSeq.map(toSpiArtifact),
      toScalaMap(task.metadata()))

  private def toSpiTaskEvent(update: A2aTaskUpdate): TaskEvent = update match {
    case status: A2aTaskUpdate.StatusUpdate =>
      new TaskStatusUpdate(toSpiStatus(status.status()), toScalaMap(status.metadata()))
    case artifact: A2aTaskUpdate.ArtifactUpdate =>
      new TaskArtifactUpdate(
        toSpiArtifact(artifact.artifact()),
        artifact.append(),
        artifact.lastChunk(),
        toScalaMap(artifact.metadata()))
  }

  private def toSpiStatus(status: A2aTask.Status): TaskStatus =
    new TaskStatus(toSpiState(status.state()), toSpiParts(status.message()), status.timestamp())

  private def toSpiState(state: A2aTask.State): TaskState = state match {
    case A2aTask.State.SUBMITTED      => TaskState.Submitted
    case A2aTask.State.WORKING        => TaskState.Working
    case A2aTask.State.INPUT_REQUIRED => TaskState.InputRequired
    case A2aTask.State.AUTH_REQUIRED  => TaskState.AuthRequired
    case A2aTask.State.COMPLETED      => TaskState.Completed
    case A2aTask.State.FAILED         => TaskState.Failed
    case A2aTask.State.CANCELED       => TaskState.Canceled
    case A2aTask.State.REJECTED       => TaskState.Rejected
  }

  private def toSpiArtifact(artifact: A2aTask.Artifact): Artifact =
    new Artifact(artifact.artifactId(), artifact.name().toScala, toSpiParts(artifact.parts()))

  private def toSpiParts(parts: java.util.List[A2aPart]): Seq[A2aEndpointDescriptor.Part] =
    parts.asScala.toSeq.map(toSpiPart)

  private def toSpiPart(part: A2aPart): A2aEndpointDescriptor.Part = {
    val content: PartContent = part.content() match {
      case text: A2aPart.Content.Text => new TextContent(text.text())
      case data: A2aPart.Content.Data => new DataContent(toScala(data.value()))
      case url: A2aPart.Content.Url   => new UrlContent(url.url())
      case raw: A2aPart.Content.Raw   => new RawContent(raw.base64())
      case _: A2aPart.Content.Unknown =>
        throw new IllegalArgumentException(
          "A2aPart.Content.Unknown cannot be used in an agent message, a task, or a task update")
    }
    new A2aEndpointDescriptor.Part(
      content,
      part.mediaType().toScala,
      part.filename().toScala,
      toScalaMap(part.metadata()))
  }
}

private object TaskChanges {

  private sealed trait Input
  private final case class SecondRead(task: Option[A2aTask]) extends Input
  private final case class Update(update: A2aTaskUpdate) extends Input

  /** How long the updates of a task continue after the second read did not find the task. */
  private val UpdatesAfterTaskGone = 1.second

  /**
   * The changes of a task after `snapshot`. When the source runs, it starts the updates, reads the task again, and
   * emits the changes that the second read shows. Then it emits the updates that the second read did not cover. When
   * the second read does not find the task, the source completes after [[UpdatesAfterTaskGone]].
   */
  def source(
      snapshot: A2aTask,
      taskUpdates: () => Future[Source[A2aTaskUpdate, NotUsed]],
      readTask: () => Future[Option[A2aTask]])(implicit
      executionContext: ExecutionContext): Source[A2aTaskUpdate, NotUsed] =
    Source
      .lazySource { () =>
        val started = Promise[NotUsed]()

        val updates = Source
          .futureSource(taskUpdates())
          .mapMaterializedValue { materialized =>
            started.completeWith(materialized)
            NotUsed
          }
          .map(Update(_))

        val secondRead = started.future.flatMap(_ => readTask())

        // emits nothing, and completes only when the task is gone
        val taskGone = Source.future(secondRead).flatMapConcat {
          case Some(_) => Source.never[Input]
          case None    => Source.never[Input].takeWithin(UpdatesAfterTaskGone)
        }

        val updatesUntilTaskGone = updates.merge(taskGone, eagerComplete = true)

        // concat starts the updates before the second read completes
        Source.future(secondRead).map(SecondRead(_)).concat(updatesUntilTaskGone).statefulMapConcat { () =>
          val changes = new TaskChanges(snapshot)

          {
            case SecondRead(task) => task.toList.flatMap(changes.onSecondRead)
            case Update(update)   => changes.onUpdate(update)
          }
        }
      }
      .mapMaterializedValue(_ => NotUsed)

  /** True for a terminal state, and for a state that waits for the caller. */
  private def endsStream(state: A2aTask.State): Boolean = state match {
    case A2aTask.State.COMPLETED | A2aTask.State.FAILED | A2aTask.State.CANCELED | A2aTask.State.REJECTED => true
    case A2aTask.State.INPUT_REQUIRED | A2aTask.State.AUTH_REQUIRED                                       => true
    case A2aTask.State.SUBMITTED | A2aTask.State.WORKING                                                  => false
  }
}

/** Tracks what the caller knows about a task, starting from `snapshot`. */
private final class TaskChanges(snapshot: A2aTask) {
  import TaskChanges.endsStream

  private var lastStatus = snapshot.status()
  private var lastStatusMetadata = java.util.Map.of[String, Object]()
  private var secondReadTimestamp = Instant.MIN
  private var completeArtifacts = snapshot
    .artifacts()
    .asScala
    .map(artifact =>
      artifact.artifactId() -> new A2aTaskUpdate.ArtifactUpdate(artifact, false, true, java.util.Map.of()))
    .toMap

  /** The changes since the snapshot: the artifacts, then the status. */
  def onSecondRead(task: A2aTask): List[A2aTaskUpdate] = {
    val artifacts = task.artifacts().asScala.toList.map(A2aTaskUpdate.artifact)
    val changes = (artifacts :+ A2aTaskUpdate.status(task.status())).filter(recordIfNew)

    secondReadTimestamp = task.status().timestamp()
    changes
  }

  /** The update, or nothing when the caller already has it. */
  def onUpdate(update: A2aTaskUpdate): List[A2aTaskUpdate] =
    List(update).filter(recordIfNew)

  private def recordIfNew(update: A2aTaskUpdate): Boolean = update match {
    case update: A2aTaskUpdate.StatusUpdate   => recordStatusIfNew(update)
    case update: A2aTaskUpdate.ArtifactUpdate => recordArtifactIfNew(update)
  }

  private def recordStatusIfNew(update: A2aTaskUpdate.StatusUpdate): Boolean = {
    val status = update.status()
    val outdated = status.timestamp().isBefore(secondReadTimestamp) && !endsStream(status.state())
    val duplicate = status == lastStatus && addsNoMetadata(update.metadata(), lastStatusMetadata)
    val isNew = !duplicate && !outdated

    if (isNew) {
      lastStatus = status
      lastStatusMetadata = update.metadata()
    }
    isNew
  }

  private def recordArtifactIfNew(update: A2aTaskUpdate.ArtifactUpdate): Boolean = {
    val artifact = update.artifact()
    val complete = !update.append() && update.lastChunk()

    if (complete) {
      val duplicate = completeArtifacts.get(artifact.artifactId()).exists { last =>
        artifact == last.artifact() && addsNoMetadata(update.metadata(), last.metadata())
      }

      if (!duplicate) completeArtifacts += artifact.artifactId() -> update
      !duplicate
    } else {
      completeArtifacts -= artifact.artifactId()
      true
    }
  }

  private def addsNoMetadata(
      metadata: java.util.Map[String, Object],
      lastMetadata: java.util.Map[String, Object]): Boolean =
    metadata.isEmpty || metadata == lastMetadata
}
