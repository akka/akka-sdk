/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.client

import java.util.Optional
import java.util.concurrent.CompletionStage

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._
import scala.jdk.OptionConverters._

import akka.Done
import akka.NotUsed
import akka.annotation.InternalApi
import akka.javasdk.Metadata
import akka.javasdk.agent.task.Task
import akka.javasdk.agent.task.TaskAttachment
import akka.javasdk.agent.task.TaskDefinition
import akka.javasdk.agent.task.TaskEntity
import akka.javasdk.agent.task.TaskException
import akka.javasdk.agent.task.TaskNotification
import akka.javasdk.agent.task.TaskSnapshot
import akka.javasdk.agent.task.TaskState
import akka.javasdk.agent.task.TaskStatus
import akka.javasdk.client.TaskClient
import akka.javasdk.impl.MetadataImpl
import akka.javasdk.impl.agent.TaskRuleRunner
import akka.javasdk.impl.agent.task.TaskNotFoundCommandException
import akka.javasdk.impl.serialization.Serializer
import akka.runtime.sdk.spi.BytesPayload
import akka.runtime.sdk.spi.EntityRequest
import akka.runtime.sdk.spi.SpiMetadata
import akka.runtime.sdk.spi.{ ComponentClients => RuntimeComponentClients }
import akka.stream.Materializer
import akka.stream.javadsl.Source
import akka.stream.scaladsl.Sink
import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 */
@InternalApi
private[javasdk] final class TaskClientImpl(
    taskId: String,
    runtimeComponentClients: RuntimeComponentClients,
    serializer: Serializer,
    callMetadata: Option[Metadata],
    materializer: Materializer,
    defaultExpireAfter: Option[java.time.Duration])(implicit ec: ExecutionContext)
    extends TaskClient {

  private val log = LoggerFactory.getLogger(classOf[TaskClientImpl])

  private val TaskEntityComponentId = "akka-task"

  private val taskRuleRunner = new TaskRuleRunner(materializer.system, serializer)

  private def spiMetadata: SpiMetadata = callMetadata.fold(SpiMetadata.empty)(MetadataImpl.toSpi)

  override def createAsync[R](task: Task[R]): CompletionStage[String] = {
    log.debug(
      "createTask: id=[{}] description=[{}] resultType=[{}]",
      taskId,
      task.description(),
      task.resultType().getName)
    val attachments = task.attachments().asScala.map(TaskAttachment.fromMessageContent(_)).asJava
    val ruleClassNames = task.ruleClasses().asScala.map(_.getName).asJava
    val expireAfter = task.expireAfter().toScala.orElse(defaultExpireAfter)
    val createRequest = new TaskEntity.CreateRequest(
      task.name(),
      task.description(),
      task.instructions(),
      task.resultType().getName,
      task.dependencyTaskIds(),
      attachments,
      ruleClassNames,
      expireAfter.orNull)
    val createPayload = serializer.toBytes(createRequest)
    log.debug("createTask: sending Create to entity [{}], payload contentType=[{}]", taskId, createPayload.contentType)
    runtimeComponentClients.eventSourcedEntityClient
      .send(new EntityRequest(TaskEntityComponentId, taskId, "Create", createPayload, spiMetadata))
      .map { reply =>
        // Other error replies, such as "Task already exists", keep the id as the result.
        reply.exceptionPayload.foreach { exBytes =>
          serializer.json.exceptionFromBytes(exBytes) match {
            case _: TaskNotFoundCommandException => throw new TaskException.NotFound(taskId)
            case _                               =>
          }
        }
        log.debug("createTask: entity [{}] created successfully", taskId)
        taskId
      }
      .asJava
  }

  override def getAsync[R](taskDefinition: TaskDefinition[R]): CompletionStage[TaskSnapshot[R]] = {
    log.debug("getTask: id=[{}]", taskId)
    runtimeComponentClients.eventSourcedEntityClient
      .send(new EntityRequest(TaskEntityComponentId, taskId, "GetState", BytesPayload.empty, spiMetadata))
      .map { reply =>
        reply.exceptionPayload match {
          case Some(exBytes) =>
            throw errorReply(exBytes)
          case None =>
            val taskState = serializer.fromBytes[TaskState](classOf[TaskState], reply.payload)
            log.debug("getTask: id=[{}] status=[{}]", taskId, taskState.status())
            new TaskSnapshot[R](
              taskState.name(),
              taskState.description(),
              taskState.instructions(),
              taskState.status(),
              deserializeResult(taskState, taskDefinition),
              taskState.failureReason())
        }
      }
      .asJava
  }

  override def resultAsync[R](taskDefinition: TaskDefinition[R]): CompletionStage[R] = {
    log.debug("resultAsync: subscribing to notifications for task [{}]", taskId)

    val notificationReq = new EntityRequest(TaskEntityComponentId, taskId, "", BytesPayload.empty, spiMetadata)

    // We need to handle the case where the task is already terminal when we subscribe.
    // The approach: subscribe to notifications first, then check current state. If already
    // terminal, return immediately. If not, wait for the notification.
    //
    // Ordering matters: the notification subscription must be established before we check
    // state, otherwise we could miss a completion that happens between the state check and
    // the subscription. We use mapMaterializedValue to detect when the notification stream
    // has been materialized, then chain the state check after that point.
    val subscribed = Promise[Done]()

    val notificationResult: Future[R] = runtimeComponentClients.eventSourcedEntityClient
      .notificationStream(notificationReq)
      .mapMaterializedValue { mat =>
        subscribed.success(Done)
        mat
      }
      .map(reply => serializer.fromBytes(reply.payload))
      .filter {
        case rejected: TaskNotification.ResultRejected =>
          log.debug("resultAsync: task [{}] result rejected by [{}], waiting", taskId, rejected.ruleClassName())
          false
        case _ => true
      }
      .map {
        case completed: TaskNotification.Completed =>
          log.debug("resultAsync: task [{}] completed via notification", taskId)
          deserializeResultFromString(completed.result(), taskDefinition)
        case failed: TaskNotification.Failed =>
          log.debug("resultAsync: task [{}] failed via notification: {}", taskId, failed.reason())
          throw new TaskException.Failed(taskId, failed.reason())
        case cancelled: TaskNotification.Cancelled =>
          log.debug("resultAsync: task [{}] cancelled via notification: {}", taskId, cancelled.reason())
          throw new TaskException.Cancelled(taskId, cancelled.reason())
        case other =>
          throw new IllegalStateException(s"Unexpected notification type for task [$taskId]: ${other.getClass.getName}")
      }
      .take(1)
      .runWith(Sink.head)(materializer)

    // After the subscription is in place, check if the task is already terminal.
    // If it is, return the result immediately. If not, wait for the notification.
    subscribed.future
      .flatMap { _ =>
        log.debug("resultAsync: subscription established for task [{}], checking current state", taskId)
        getAsync(taskDefinition).asScala
      }
      .flatMap { snapshot =>
        snapshot.status() match {
          case TaskStatus.COMPLETED =>
            log.debug("resultAsync: task [{}] already completed", taskId)
            Future.successful(
              snapshot
                .result()
                .orElseThrow(() => new IllegalStateException(s"Task [$taskId] is COMPLETED but has no result")))
          case TaskStatus.FAILED =>
            log.debug("resultAsync: task [{}] already failed", taskId)
            Future.failed(
              new TaskException.Failed(
                taskId,
                snapshot
                  .failureReason()
                  .orElseThrow(() => new IllegalStateException(s"Task [$taskId] is FAILED but has no failure reason"))))
          case TaskStatus.CANCELLED =>
            log.debug("resultAsync: task [{}] already cancelled", taskId)
            Future.failed(
              new TaskException.Cancelled(
                taskId,
                snapshot
                  .failureReason()
                  .orElseThrow(() =>
                    new IllegalStateException(s"Task [$taskId] is CANCELLED but has no failure reason"))))
          case _ =>
            log.debug(
              "resultAsync: task [{}] not yet terminal ({}), waiting for notification",
              taskId,
              snapshot.status())
            notificationResult
        }
      }
      .asJava
  }

  override def assignAsync(assignee: String): CompletionStage[Done] = {
    log.debug("assignTask: id=[{}] assignee=[{}]", taskId, assignee)
    val payload = serializer.toBytes(assignee)
    sendCommand("Assign", payload)
  }

  override def completeAsync[R](taskDefinition: TaskDefinition[R], result: R): CompletionStage[Done] = {
    log.debug("completeTask: id=[{}]", taskId)
    val resultJson = result match {
      case s: String => s
      case other     => serializer.json.toJsonString(other)
    }
    runtimeComponentClients.eventSourcedEntityClient
      .send(new EntityRequest(TaskEntityComponentId, taskId, "GetState", BytesPayload.empty, spiMetadata))
      .flatMap { reply =>
        reply.exceptionPayload match {
          case Some(exBytes) =>
            throw errorReply(exBytes)
          case None =>
            val taskState = serializer.fromBytes[TaskState](classOf[TaskState], reply.payload)
            taskRuleRunner.evaluate(taskState, resultJson) match {
              case TaskRuleRunner.RuleOutcome.Accepted =>
                sendCommand("Complete", serializer.toBytes(resultJson)).asScala
              case TaskRuleRunner.RuleOutcome.Rejected(ruleClassName, reason) =>
                log.warn(
                  "Task [{}] [{}] completion rejected by rule [{}]: {}",
                  taskState.name(),
                  taskId,
                  ruleClassName,
                  reason)
                val rejectRequest = new TaskEntity.RejectResultRequest(ruleClassName, reason)
                sendCommand("RejectResult", serializer.toBytes(rejectRequest)).asScala
            }
        }
      }
      .asJava
  }

  override def failAsync(reason: String): CompletionStage[Done] = {
    log.debug("failTask: id=[{}] reason=[{}]", taskId, reason)
    sendCommand("Fail", serializer.toBytes(reason))
  }

  override def cancelAsync(reason: String): CompletionStage[Done] = {
    log.debug("cancelTask: id=[{}] reason=[{}]", taskId, reason)
    sendCommand("Cancel", serializer.toBytes(reason))
  }

  override def deleteAsync(): CompletionStage[Done] = {
    log.debug("deleteTask: id=[{}]", taskId)
    sendCommand("Delete", BytesPayload.empty)
  }

  override def notificationStream(): Source[TaskNotification, NotUsed] = {
    log.debug("notificationStream: id=[{}]", taskId)
    val req = new EntityRequest(TaskEntityComponentId, taskId, "", BytesPayload.empty, spiMetadata)
    runtimeComponentClients.eventSourcedEntityClient
      .notificationStream(req)
      .map(reply => serializer.fromBytes(reply.payload).asInstanceOf[TaskNotification])
      .mapMaterializedValue(_ => NotUsed.notUsed())
      .asJava
  }

  private def sendCommand(methodName: String, payload: BytesPayload): CompletionStage[Done] = {
    runtimeComponentClients.eventSourcedEntityClient
      .send(new EntityRequest(TaskEntityComponentId, taskId, methodName, payload, spiMetadata))
      .map { reply =>
        reply.exceptionPayload.foreach { exBytes =>
          throw errorReply(exBytes)
        }
        Done.done()
      }
      .asJava
  }

  private def errorReply(exBytes: BytesPayload): RuntimeException =
    serializer.json.exceptionFromBytes(exBytes) match {
      case _: TaskNotFoundCommandException => new TaskException.NotFound(taskId)
      case other                           => other
    }

  private def deserializeResult[R](taskState: TaskState, taskDefinition: TaskDefinition[R]): Optional[R] = {
    validateTaskDefinition(taskState, taskDefinition)
    if (taskState.result().isPresent)
      Optional.of(deserializeResultFromString(taskState.result().get(), taskDefinition))
    else
      Optional.empty()
  }

  private def validateTaskDefinition[R](taskState: TaskState, taskDefinition: TaskDefinition[R]): Unit = {
    if (taskState.name() != taskDefinition.name()) {
      throw TaskException.TypeMismatch.forName(taskId, taskState.name(), taskDefinition.name())
    }
    if (taskState.resultTypeName() != taskDefinition.resultType().getName) {
      throw TaskException.TypeMismatch.forResultType(
        taskId,
        taskState.resultTypeName(),
        taskDefinition.resultType().getName)
    }
  }

  private def deserializeResultFromString[R](resultString: String, taskDefinition: TaskDefinition[R]): R = {
    val resultType = taskDefinition.resultType()
    if (resultType == classOf[String]) {
      // String results are stored as raw text by the runtime (not JSON-encoded)
      resultString.asInstanceOf[R]
    } else {
      serializer.json.fromJsonString(resultString, resultType)
    }
  }
}
