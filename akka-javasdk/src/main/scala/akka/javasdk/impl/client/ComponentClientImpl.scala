/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.client

import scala.concurrent.ExecutionContext

import akka.actor.typed.ActorSystem
import akka.annotation.InternalApi
import akka.javasdk.Metadata
import akka.javasdk.agent.Agent
import akka.javasdk.agent.autonomous.AutonomousAgent
import akka.javasdk.client.AgentClient
import akka.javasdk.client.AutonomousAgentClient
import akka.javasdk.client.ComponentClient
import akka.javasdk.client.EvaluatorClient
import akka.javasdk.client.EventSourcedEntityClient
import akka.javasdk.client.KeyValueEntityClient
import akka.javasdk.client.TaskClient
import akka.javasdk.client.TimedActionClient
import akka.javasdk.client.ViewClient
import akka.javasdk.client.WorkflowClient
import akka.javasdk.evaluation.DurableEvaluator
import akka.javasdk.evaluation.Evaluator
import akka.javasdk.impl.MetadataImpl
import akka.javasdk.impl.agent.autonomous.CapabilityConverter
import akka.javasdk.impl.reflection.Reflect
import akka.javasdk.impl.serialization.Serializer
import akka.runtime.sdk.spi.SpiEvaluationClient
import akka.runtime.sdk.spi.{ ComponentClients => RuntimeComponentClients }
import akka.stream.Materializer
import io.opentelemetry.api.baggage.Baggage
import io.opentelemetry.context.{ Context => OtelContext }

/**
 * INTERNAL API
 */
@InternalApi
private[javasdk] object ComponentClientImpl {

  /** The baggage key that carries the external id to the runtime. */
  val ExternalIdBaggageKey = "akka.external.id"

  /** The longest external id that the runtime lists ledger records by. */
  val MaxExternalIdLength = 256
}

/**
 * Note: new instance per call since it includes call metadata
 *
 * INTERNAL API
 */
@InternalApi
private[javasdk] final case class ComponentClientImpl(
    runtimeComponentClients: RuntimeComponentClients,
    evaluationClient: SpiEvaluationClient,
    serializer: Serializer,
    agentClassById: Map[String, Class[Agent]],
    agentCapabilityConverter: Option[CapabilityConverter],
    telemetryContext: Option[OtelContext])(implicit ec: ExecutionContext, system: ActorSystem[_])
    extends ComponentClient {

  private val callMetadata: Option[Metadata] = telemetryContext.map { context =>
    MetadataImpl.Empty.withTelemetryContext(context)
  }

  override def forTimedAction(): TimedActionClient =
    TimedActionClientImpl(runtimeComponentClients.timedActionClient, serializer, callMetadata)

  override def forKeyValueEntity(valueEntityId: String): KeyValueEntityClient =
    if (valueEntityId eq null) throw new NullPointerException("Key Value entity id is null")
    else if (valueEntityId.isEmpty) throw new IllegalArgumentException("Empty value entity id now allowed")
    else
      new KeyValueEntityClientImpl(
        runtimeComponentClients.keyValueEntityClient,
        serializer,
        callMetadata,
        valueEntityId)

  override def forEventSourcedEntity(eventSourcedEntityId: String): EventSourcedEntityClient =
    if (eventSourcedEntityId eq null) throw new NullPointerException("Event sourced entity id is null")
    else if (eventSourcedEntityId.isEmpty)
      throw new IllegalArgumentException("Empty event sourced entity id now allowed")
    else
      EventSourcedEntityClientImpl(
        runtimeComponentClients.eventSourcedEntityClient,
        serializer,
        callMetadata,
        eventSourcedEntityId)

  override def forWorkflow(workflowId: String): WorkflowClient =
    if (workflowId eq null) throw new NullPointerException("Workflow id is null")
    else if (workflowId.isEmpty) throw new IllegalArgumentException("Empty workflow id now allowed")
    else WorkflowClientImpl(runtimeComponentClients.workflowClient, serializer, callMetadata, workflowId)

  override def forView(): ViewClient = ViewClientImpl(runtimeComponentClients.viewClient, serializer, callMetadata)

  override def forAgent(): AgentClient =
    AgentClientImpl(runtimeComponentClients.agentClient, serializer, callMetadata, agentClassById, sessionId = "")

  override def forAutonomousAgent[T <: AutonomousAgent](agentClass: Class[T], agentId: String): AutonomousAgentClient =
    if (agentId eq null) throw new NullPointerException("Autonomous agent id is null")
    else if (agentId.isEmpty) throw new IllegalArgumentException("Empty autonomous agent id not allowed")
    else
      new AutonomousAgentClientImpl(
        agentId,
        Reflect.readComponentId(agentClass),
        runtimeComponentClients,
        agentCapabilityConverter,
        serializer,
        callMetadata,
        telemetryContext)

  override def forTask(taskId: String): TaskClient =
    if (taskId eq null) throw new NullPointerException("Task ID is null")
    else
      new TaskClientImpl(taskId, runtimeComponentClients, serializer, callMetadata, Materializer.matFromSystem(system))

  override def forEvaluator(evaluatorClass: Class[_]): EvaluatorClient = {
    if (evaluatorClass eq null) throw new NullPointerException("Evaluator class is null")
    val isEvaluator =
      classOf[Evaluator].isAssignableFrom(evaluatorClass) ||
      classOf[DurableEvaluator[_]].isAssignableFrom(evaluatorClass)
    if (!isEvaluator)
      throw new IllegalArgumentException(s"Class [${evaluatorClass.getName}] is not an evaluator")
    val evaluatorComponentId = Reflect.readComponentId(evaluatorClass)
    if (evaluatorComponentId.isEmpty)
      throw new IllegalArgumentException(s"Evaluator [${evaluatorClass.getName}] has no component id")
    new EvaluatorClientImpl(evaluatorComponentId, evaluationClient, telemetryContext)
  }

  override def withExternalId(externalId: String): ComponentClient = {
    if (externalId eq null) throw new NullPointerException("External id is null")
    if (externalId.isEmpty) throw new IllegalArgumentException("Empty external id not allowed")
    if (externalId.length > ComponentClientImpl.MaxExternalIdLength)
      throw new IllegalArgumentException(
        s"External id is longer than ${ComponentClientImpl.MaxExternalIdLength} characters")
    if (externalId.indexOf('\u0000') >= 0)
      throw new IllegalArgumentException("External id with the null character U+0000 not allowed")
    val context = telemetryContext.getOrElse(OtelContext.root())
    val baggage = Baggage.fromContext(context)
    if (baggage.getEntryValue(ComponentClientImpl.ExternalIdBaggageKey) ne null) this
    else
      copy(telemetryContext =
        Some(context.`with`(baggage.toBuilder.put(ComponentClientImpl.ExternalIdBaggageKey, externalId).build())))
  }

}
