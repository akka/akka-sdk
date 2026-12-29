/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Optional
import java.util.UUID

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.util.Failure
import scala.util.Success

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
import akka.runtime.sdk.spi.A2aEndpointDescriptor.CancelTaskRequest
import akka.runtime.sdk.spi.A2aEndpointDescriptor.CancelTaskResponse
import akka.runtime.sdk.spi.A2aEndpointDescriptor.Card
import akka.runtime.sdk.spi.A2aEndpointDescriptor.CurrentTask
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

    def overrides(methodName: String): Boolean =
      endpointClass.getMethod(methodName, classOf[String]).getDeclaringClass != classOf[AbstractA2aEndpoint]

    def overridesWithGetTask(methodName: String): Boolean = {
      val overridden = overrides(methodName)
      if (overridden && !overrides("getTask"))
        throw ValidationException(
          s"A2A endpoint [${endpointClass.getName}] overrides $methodName but not getTask, it must override getTask too")
      overridden
    }

    val streaming = overridesWithGetTask("taskUpdates")
    val canceling = overridesWithGetTask("cancelTask")

    def run[R](context: A2aEndpointConstructionContext)(userCode: => R): Future[R] =
      Future(Telemetry.withCurrentContext(Option(context.telemetryContext))(userCode))

    def taskEndpoint(context: A2aEndpointConstructionContext): T =
      instanceFactory(context, callContext(context, None))

    def checkedTask(methodName: String, taskId: String, task: Optional[A2aTask]): Option[A2aTask] = {
      if (task == null)
        throw new IllegalStateException(
          s"A2A endpoint [${endpointClass.getName}] returned null from $methodName, it must return an Optional")

      task.toScala.map { found =>
        if (found.taskId() != taskId)
          throw new IllegalStateException(
            s"A2A endpoint [${endpointClass.getName}] returned a task with id [${found.taskId()}] from $methodName, it must return the task with the requested id [$taskId]")
        found
      }
    }

    def readTask(endpoint: T, taskId: String): Option[A2aTask] =
      checkedTask("getTask", taskId, endpoint.getTask(taskId))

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
          case None =>
            SubscribeToTaskResponse.NotFound
          case Some(task) if isTerminal(task.status().state()) =>
            new SubscribeToTaskResponse.TaskEnded(toSpiTask(task))
          case Some(_) =>
            new SubscribeToTaskResponse.TaskStream(
              currentTaskAndUpdates(
                readTask = () => run(context)(readTask(endpoint, taskId)),
                taskUpdates = () => run(context)(taskUpdates(endpoint, taskId))))
        }
      }

    def cancel(context: A2aEndpointConstructionContext, taskId: String): Future[CancelTaskResponse] =
      run(context) {
        val endpoint = taskEndpoint(context)

        readTask(endpoint, taskId) match {
          case None =>
            CancelTaskResponse.NotFound
          case Some(task) if isTerminal(task.status().state()) =>
            CancelTaskResponse.NotCancelable
          case Some(_) =>
            checkedTask("cancelTask", taskId, endpoint.cancelTask(taskId)) match {
              case None       => CancelTaskResponse.NotCancelable
              case Some(task) => new CancelTaskResponse.Canceled(toSpiTask(task))
            }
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

          override def cancelTask(request: CancelTaskRequest): Future[CancelTaskResponse] =
            if (canceling) cancel(context, request.taskId)
            else Future.successful(CancelTaskResponse.NotSupported)
        },
      provided = false)
  }

  /**
   * The current task, then all its updates. Starts the updates before it reads the task. Empty when there is no task. A
   * failure of the updates comes after the current task.
   */
  private def currentTaskAndUpdates(
      readTask: () => Future[Option[A2aTask]],
      taskUpdates: () => Future[Source[A2aTaskUpdate, NotUsed]])(implicit
      executionContext: ExecutionContext): Source[TaskEvent, NotUsed] =
    Source
      .lazySource { () =>
        val updatesStarted = Promise[NotUsed]()

        val updates = Source
          .futureSource(taskUpdates())
          .mapMaterializedValue { materialized =>
            updatesStarted.completeWith(materialized)
            NotUsed
          }
          .map(update => Success(Some(toSpiTaskEvent(update))))
          .recover { case failure => Failure(failure) }

        val currentTask = Source
          .future(updatesStarted.future.transformWith(_ => readTask()))
          .map(found => Success(found.map(task => new CurrentTask(toSpiTask(task)))))

        // concat starts the updates while it waits for the current task
        currentTask
          .concat(updates)
          .map(_.get)
          .takeWhile(_.isDefined)
          .collect { case Some(event) => event }
      }
      .mapMaterializedValue(_ => NotUsed)

  private def isTerminal(state: A2aTask.State): Boolean = state match {
    case A2aTask.State.COMPLETED | A2aTask.State.FAILED | A2aTask.State.CANCELED | A2aTask.State.REJECTED => true
    case A2aTask.State.SUBMITTED | A2aTask.State.WORKING                                                  => false
    case A2aTask.State.INPUT_REQUIRED | A2aTask.State.AUTH_REQUIRED                                       => false
  }

  private def toSdkUserMessage(message: UserMessage): A2aUserMessage =
    new A2aUserMessage(
      message.messageId,
      message.contextId,
      message.taskId.toJava,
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
