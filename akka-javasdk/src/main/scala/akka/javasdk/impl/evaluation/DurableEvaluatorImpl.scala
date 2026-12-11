/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.evaluation

import java.lang.reflect.Method
import java.util

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters.JavaDurationOps
import scala.jdk.OptionConverters._

import akka.Done
import akka.annotation.InternalApi
import akka.javasdk.Tracing
import akka.javasdk.evaluation.DurableEvaluator
import akka.javasdk.evaluation.EvaluationContext
import akka.javasdk.evaluation.Subject
import akka.javasdk.impl.ErrorHandling
import akka.javasdk.impl.evaluation.DurableEvaluatorEffects.CompleteTransition
import akka.javasdk.impl.evaluation.DurableEvaluatorEffects.EffectImpl
import akka.javasdk.impl.evaluation.DurableEvaluatorEffects.InconclusiveTransition
import akka.javasdk.impl.evaluation.DurableEvaluatorEffects.NoPersistence
import akka.javasdk.impl.evaluation.DurableEvaluatorEffects.NotApplicableTransition
import akka.javasdk.impl.evaluation.DurableEvaluatorEffects.StepTransition
import akka.javasdk.impl.evaluation.DurableEvaluatorEffects.UpdateState
import akka.javasdk.impl.evaluation.DurableEvaluatorProtocol.EvaluationData
import akka.javasdk.impl.evaluation.DurableEvaluatorProtocol.Outcome
import akka.javasdk.impl.evaluation.DurableEvaluatorProtocol.StateEnvelope
import akka.javasdk.impl.evaluation.DurableEvaluatorProtocol.SubjectData
import akka.javasdk.impl.evaluation.DurableEvaluatorProtocol.TriggerSource
import akka.javasdk.impl.serialization.Serializer
import akka.javasdk.impl.telemetry.SpanTracingImpl
import akka.javasdk.impl.telemetry.Telemetry
import akka.javasdk.impl.workflow.WorkflowDescriptor
import akka.runtime.sdk.spi.BytesPayload
import akka.runtime.sdk.spi.SpiEntity
import akka.runtime.sdk.spi.SpiEvaluator
import akka.runtime.sdk.spi.SpiMetadata
import akka.runtime.sdk.spi.SpiWorkflow
import akka.runtime.sdk.spi.SpiWorkflowEvaluator
import akka.util.ByteString
import com.typesafe.config.Config
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.{ Context => OtelContext }
import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 */
@InternalApi
private[javasdk] object DurableEvaluatorImpl {

  /**
   * Built-in final step: records the evaluation outcome with the runtime and deletes the instance. Also, the failover
   * target when a step exhausts its retries or the evaluation times out, so every run terminates with a recorded
   * outcome.
   */
  val RecordStepName = "_record-evaluation"

  final class EvaluationContextImpl(
      id: String,
      evaluationSubject: Subject,
      evaluationAttributes: util.Map[String, String],
      evaluationConfig: Config,
      telemetryContext: Option[OtelContext],
      tracerFactory: () => Tracer)
      extends EvaluationContext {
    private val unmodifiableAttributes = util.Collections.unmodifiableMap(evaluationAttributes)
    override def subject(): Subject = evaluationSubject
    override def evaluationId(): String = id
    override def attributes(): util.Map[String, String] = unmodifiableAttributes
    override def config(): Config = evaluationConfig
    override def tracing(): Tracing = new SpanTracingImpl(telemetryContext, tracerFactory)
  }

  // FIXME: wrap in knownOr once SpiEvaluator.TriggerSource has an Unknown value
  // https://github.com/lightbend/akka-runtime/issues/5921
  private def toProtocolTriggerSource(source: SpiEvaluator.TriggerSource): TriggerSource =
    source match {
      case SpiEvaluator.TriggerSource.Manual        => TriggerSource.MANUAL
      case SpiEvaluator.TriggerSource.OnInteraction => TriggerSource.ON_INTERACTION
    }

  private def toSpiTriggerSource(source: TriggerSource): SpiEvaluator.TriggerSource =
    source match {
      case TriggerSource.MANUAL         => SpiEvaluator.TriggerSource.Manual
      case TriggerSource.ON_INTERACTION => SpiEvaluator.TriggerSource.OnInteraction
    }
}

/**
 * INTERNAL API
 *
 * Adapts a user [[DurableEvaluator]] to the [[SpiWorkflowEvaluator]] expected by the runtime. The evaluator is hosted
 * as a workflow — one instance per evaluation, started by the runtime with the structured trigger — with a built-in
 * final step that records the outcome and deletes the instance. `configFor` gives the config for an evaluation of a
 * subject, read from the running service at the start and at each step.
 */
@InternalApi
private[javasdk] final class DurableEvaluatorImpl[S, E <: DurableEvaluator[S]](
    workflowId: String,
    evaluatorClass: Class[E],
    stateClass: Class[S],
    factory: Option[OtelContext] => E,
    recorder: SpiEvaluator.EvaluationRecorder,
    serializer: Serializer,
    sdkExecutionContext: ExecutionContext,
    configFor: Subject => Config,
    tracerFactory: () => Tracer)
    extends SpiWorkflowEvaluator {

  import DurableEvaluatorImpl._

  private val log = LoggerFactory.getLogger(evaluatorClass)
  private implicit val executionContext: ExecutionContext = sdkExecutionContext

  // step methods: zero or one arg methods returning DurableEvaluator.Effect, defined in the
  // evaluator class or inherited (onEvaluation is the built-in entry point, not a step)
  private val stepMethods: Map[String, Method] = {
    def allMethods(c: Class[_]): Seq[Method] =
      if (c == null || c == classOf[Object]) Seq.empty
      else c.getDeclaredMethods.toSeq ++ allMethods(c.getSuperclass)

    allMethods(evaluatorClass)
      .filter { m =>
        m.getReturnType == classOf[DurableEvaluator.Effect] &&
        m.getParameterCount <= 1 &&
        !m.isSynthetic &&
        m.getName != "onEvaluation"
      }
      .map(m => WorkflowDescriptor.stepMethodName(m) -> m)
      .toMap
  }

  private val failedOutcomePayload =
    serializer.toBytes(Outcome.failed("Evaluation failed"))

  override def configuration: SpiWorkflow.WorkflowConfig = {
    val settings = factory(None).settings()

    // a step that exhausts its retries fails over to the record step, so the failure is recorded
    // and the instance cleaned up rather than the workflow staying failed forever
    def recordFailure(maxRetries: Int) =
      new SpiWorkflow.RecoverStrategy(
        maxRetries,
        failoverTo = new SpiWorkflow.StepTransition(RecordStepName, Some(failedOutcomePayload)))

    // the record step retries forever
    val recordStepConfig = new SpiWorkflow.StepConfig(
      RecordStepName,
      stepTimeout = None,
      recoveryStrategy = Some(recordFailure(Int.MaxValue)))

    new SpiWorkflow.WorkflowConfig(
      workflowTimeout = settings.evaluationTimeout().toScala.map(_.toScala),
      // after an evaluation timeout the failover record step must also keep retrying forever
      failoverRecoverStrategy = Some(recordFailure(Int.MaxValue)),
      defaultStepTimeout = settings.defaultStepTimeout().toScala.map(_.toScala),
      defaultStepRecoverStrategy = Some(
        recordFailure(settings.maxStepRetries().toScala.map(_.intValue()).getOrElse(0))),
      stepConfigs = Map(RecordStepName -> recordStepConfig),
      passivationDelay = None)
  }

  override def handleEvaluationStart(
      state: Option[SpiWorkflow.State],
      trigger: SpiEvaluator.Trigger,
      telemetryContext: OtelContext): Future[SpiWorkflow.CommandEffect] = {
    val ack = serializer.toBytes(Done.getInstance())
    if (state.exists(_.nonEmpty)) {
      // at-least-once delivery from the trigger projection: ack the duplicate start so it can advance
      Future.successful(new SpiWorkflow.ReadOnlyEffect(ack, SpiMetadata.empty))
    } else {
      val startContext = Option(telemetryContext)
      Future {
        Telemetry.withCurrentContext(startContext) {
          val subject = EvaluationConversions.toSdkSubject(trigger.subject)
          val attributes = trigger.attributes.asJava
          val triggerSource = toProtocolTriggerSource(trigger.source)
          val evaluator = factory(startContext)
          val context =
            new EvaluationContextImpl(workflowId, subject, attributes, configFor(subject), startContext, tracerFactory)
          evaluator._internalSetup(evaluator.emptyState(), context)
          val effect = evaluator.onEvaluation(context)
          effect match {
            case EffectImpl(persistence, transition) =>
              // the envelope is always persisted on start, even without a state update, so the
              // trigger survives recovery and a duplicate start is detected
              val newUserState = persistence match {
                case UpdateState(newState) => Some(newState)
                case NoPersistence         => None
              }
              new SpiWorkflow.CommandTransitionalEffect(
                envelopePersistence(
                  triggerSource,
                  SubjectData.of(subject, sessionId(trigger.subject).orNull),
                  attributes,
                  newUserState),
                toSpiTransition(transition),
                ack,
                SpiMetadata.empty)
          }
        }
      }
    }
  }

  override def handleCommand(
      userState: Option[SpiWorkflow.State],
      command: SpiEntity.Command): Future[SpiWorkflow.CommandEffect] =
    // command handling is built in: the runtime starts the evaluation via handleEvaluationStart,
    // there are no user-defined command handlers
    Future.failed(
      new IllegalArgumentException(
        s"Unexpected command [${command.name}] for DurableEvaluator [${evaluatorClass.getName}], " +
        "a durable evaluator does not accept commands"))

  override def invokeStep(
      userState: Option[BytesPayload],
      stepCommand: SpiWorkflow.StepCommand): Future[SpiWorkflow.StepResult] = {
    // the envelope is persisted on start, before any step can run, so it is always there
    val envelope = decodeEnvelope(userState).getOrElse {
      throw new IllegalStateException(
        s"Evaluation [$workflowId] has no state for step [${stepCommand.stepName}], was the evaluation started by the runtime?")
    }
    if (stepCommand.stepName == RecordStepName) {
      recordOutcome(envelope, stepCommand)
    } else {
      val stepMethod = stepMethods.getOrElse(
        stepCommand.stepName,
        throw new IllegalArgumentException(
          s"Step [${stepCommand.stepName}] not found in DurableEvaluator [${evaluatorClass.getName}], " +
          s"known steps: [${stepMethods.keys.mkString(", ")}]"))

      val stepContext = Option(stepCommand.telemetryContext)
      Future {
        Telemetry.withCurrentContext(stepContext) {
          val evaluator = factory(stepContext)
          val subject = envelope.subject().toSubject()
          evaluator._internalSetup(
            decodeUserState(envelope),
            new EvaluationContextImpl(
              workflowId,
              subject,
              envelope.attributes(),
              configFor(subject),
              stepContext,
              tracerFactory))
          val effect =
            if (stepMethod.getParameterCount == 1) {
              val input = stepCommand.input match {
                case Some(payload) => serializer.fromBytes(stepMethod.getParameterTypes()(0), payload)
                case None          => null
              }
              invokeStepMethod(stepMethod, evaluator, Some(input))
            } else {
              invokeStepMethod(stepMethod, evaluator, None)
            }
          effect match {
            case EffectImpl(persistence, transition) =>
              new SpiWorkflow.StepTransitionalEffect(
                toSpiPersistence(persistence, envelope),
                toSpiTransition(transition))
          }
        }
      }
    }
  }

  private def recordOutcome(
      envelope: StateEnvelope,
      stepCommand: SpiWorkflow.StepCommand): Future[SpiWorkflow.StepResult] = {
    val outcome = stepCommand.input match {
      case Some(payload) => serializer.fromBytes(classOf[Outcome], payload)
      case None          => throw new IllegalStateException(s"Missing outcome input for [$RecordStepName] step")
    }
    // the trigger the evaluation was started with, rebuilt from the persisted envelope, so the
    // recorded result is linked to the evaluated subject
    val trigger = new SpiEvaluator.Trigger(
      workflowId,
      toSpiTriggerSource(envelope.triggerSource()),
      toSpiSubject(envelope.subject()),
      envelope.attributes().asScala.toMap)
    // recording is idempotent on the evaluation id: this step is retried until it succeeds
    recorder.recordResult(trigger, toSpiResult(outcome), stepCommand.telemetryContext).map { _ =>
      log.debug("Evaluation [{}] finished with [{}]", workflowId, outcome.kind())
      // TODO end or delete or a setting for that?
      new SpiWorkflow.StepTransitionalEffect(SpiWorkflow.NoPersistence, SpiWorkflow.Delete)
    }
  }

  private def toSpiResult(outcome: Outcome): SpiEvaluator.Result =
    outcome.kind() match {
      case Outcome.Kind.COMPLETED =>
        if (outcome.evaluation() == null)
          throw new IllegalStateException(s"Completed outcome of evaluation [$workflowId] carries no evaluation")
        new SpiEvaluator.CompletedResult(toSpiEvaluation(outcome.evaluation()))
      case Outcome.Kind.INCONCLUSIVE   => new SpiEvaluator.InconclusiveResult(outcome.reason())
      case Outcome.Kind.NOT_APPLICABLE => new SpiEvaluator.NotApplicableResult(outcome.reason())
      case Outcome.Kind.FAILED         => new SpiEvaluator.FailedResult(outcome.reason())
    }

  private def toSpiEvaluation(data: EvaluationData): SpiEvaluator.Evaluation =
    new SpiEvaluator.Evaluation(
      data.passed(),
      data.explanation(),
      Option(data.score()).map(_.doubleValue()),
      Option(data.label()),
      data.attributes().asScala.toMap)

  private def invokeStepMethod(method: Method, evaluator: E, input: Option[Any]): DurableEvaluator.Effect =
    try {
      method.setAccessible(true)
      input match {
        case Some(value) => method.invoke(evaluator, value.asInstanceOf[AnyRef]).asInstanceOf[DurableEvaluator.Effect]
        case None        => method.invoke(evaluator).asInstanceOf[DurableEvaluator.Effect]
      }
    } catch {
      case e: java.lang.reflect.InvocationTargetException =>
        throw ErrorHandling.unwrapInvocationTargetException(e)
    }

  private def toSpiPersistence(
      persistence: DurableEvaluatorEffects.Persistence[Any],
      envelope: StateEnvelope): SpiWorkflow.Persistence =
    persistence match {
      case UpdateState(newState) =>
        envelopePersistence(envelope.triggerSource(), envelope.subject(), envelope.attributes(), Some(newState))
      case NoPersistence => SpiWorkflow.NoPersistence
    }

  private def sessionId(subject: SpiEvaluator.Subject): Option[String] =
    subject match {
      case interaction: SpiEvaluator.Interaction => interaction.sessionId
      case _: SpiEvaluator.Workflow              => None
    }

  private def toSpiSubject(subject: SubjectData): SpiEvaluator.Subject =
    subject match {
      case interaction: SubjectData.Interaction =>
        new SpiEvaluator.Interaction(
          interaction.interactionId(),
          interaction.agentComponentId(),
          Option(interaction.flowId()),
          Option(interaction.sessionId()))
      case workflow: SubjectData.Workflow =>
        new SpiEvaluator.Workflow(workflow.workflowId(), workflow.workflowComponentId())
    }

  private def envelopePersistence(
      triggerSource: TriggerSource,
      subject: SubjectData,
      attributes: util.Map[String, String],
      userState: Option[Any]): SpiWorkflow.UpdateState = {
    val envelope = userState match {
      case Some(state) =>
        val payload = serializer.toBytes(state)
        StateEnvelope.of(triggerSource, subject, attributes, payload.bytes.toArrayUnsafe(), payload.contentType)
      case None =>
        StateEnvelope.of(triggerSource, subject, attributes, null, null)
    }
    new SpiWorkflow.UpdateState(serializer.toBytes(envelope))
  }

  private def toSpiTransition(transition: DurableEvaluatorEffects.Transition): SpiWorkflow.Transition =
    transition match {
      case StepTransition(stepName, input, declaringClass) =>
        if (!declaringClass.isAssignableFrom(evaluatorClass)) {
          throw new IllegalArgumentException(
            s"DurableEvaluator [${evaluatorClass.getName}] transitions to step [$stepName] from another class " +
            s"[${declaringClass.getName}], which is not allowed.")
        }
        new SpiWorkflow.StepTransition(stepName, input.map(serializer.toBytes))
      case CompleteTransition(evaluation) =>
        new SpiWorkflow.StepTransition(RecordStepName, Some(serializer.toBytes(Outcome.completed(evaluation))))
      case InconclusiveTransition(reason) =>
        new SpiWorkflow.StepTransition(RecordStepName, Some(serializer.toBytes(Outcome.inconclusive(reason))))
      case NotApplicableTransition(reason) =>
        new SpiWorkflow.StepTransition(RecordStepName, Some(serializer.toBytes(Outcome.notApplicable(reason))))
    }

  private def decodeEnvelope(userState: Option[BytesPayload]): Option[StateEnvelope] =
    userState.collect {
      case payload if payload.nonEmpty => serializer.fromBytes(classOf[StateEnvelope], payload)
    }

  private def decodeUserState(envelope: StateEnvelope): S =
    if (envelope.userState() == null) factory(None).emptyState()
    else
      serializer.fromBytes(
        stateClass,
        new BytesPayload(ByteString.fromArrayUnsafe(envelope.userState()), envelope.userStateContentType()))

  // deprecated SPI methods, not used by the current runtime protocol
  override def executeStep(
      stepName: String,
      input: Option[BytesPayload],
      userState: Option[BytesPayload]): Future[BytesPayload] =
    Future.failed(new UnsupportedOperationException(s"executeStep is not supported for DurableEvaluator"))

  override def transition(
      stepName: String,
      result: Option[BytesPayload],
      userState: Option[BytesPayload]): Future[SpiWorkflow.TransitionalOnlyEffect] =
    Future.failed(new UnsupportedOperationException(s"transition is not supported for DurableEvaluator"))
}
