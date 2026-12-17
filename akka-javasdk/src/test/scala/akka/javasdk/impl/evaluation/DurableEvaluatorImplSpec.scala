/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.evaluation

import java.util

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import scala.jdk.OptionConverters._

import akka.Done
import akka.javasdk.evaluation.ConfiguredDurableEvaluator
import akka.javasdk.evaluation.SpanRecordingDurableEvaluator
import akka.javasdk.evaluation.Subject
import akka.javasdk.evaluation.TranscriptQualityEvaluator
import akka.javasdk.impl.evaluation.DurableEvaluatorImpl.RecordStepName
import akka.javasdk.impl.evaluation.DurableEvaluatorProtocol.Outcome
import akka.javasdk.impl.evaluation.DurableEvaluatorProtocol.StateEnvelope
import akka.javasdk.impl.evaluation.DurableEvaluatorProtocol.SubjectData
import akka.javasdk.impl.evaluation.DurableEvaluatorProtocol.TriggerSource
import akka.javasdk.impl.serialization.Serializer
import akka.runtime.sdk.spi
import akka.runtime.sdk.spi.BytesPayload
import akka.runtime.sdk.spi.SpiEntity
import akka.runtime.sdk.spi.SpiEvaluator
import akka.runtime.sdk.spi.SpiMetadata
import akka.runtime.sdk.spi.SpiWorkflow
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.ContextKey
import io.opentelemetry.context.{ Context => OtelContext }
import org.scalatest.OptionValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class DurableEvaluatorImplSpec extends AnyWordSpec with Matchers with OptionValues {

  private val serializer = new Serializer
  private val evaluationId = "evaluation-1"

  private final class RecorderProbe extends spi.SpiEvaluator.EvaluationRecorder {
    var recorded: Option[(SpiEvaluator.Trigger, SpiEvaluator.Result)] = None

    override def recordResult(
        trigger: SpiEvaluator.Trigger,
        result: SpiEvaluator.Result,
        telemetryContext: OtelContext): Future[Done] = {
      recorded = Some((trigger, result))
      Future.successful(Done)
    }
  }

  private def newImpl(
      recorder: SpiEvaluator.EvaluationRecorder = new RecorderProbe,
      onCreate: Option[OtelContext] => Unit = _ => ()) =
    new DurableEvaluatorImpl[TranscriptQualityEvaluator.State, TranscriptQualityEvaluator](
      evaluationId,
      classOf[TranscriptQualityEvaluator],
      classOf[TranscriptQualityEvaluator.State],
      context => {
        onCreate(context)
        new TranscriptQualityEvaluator
      },
      recorder,
      serializer,
      ExecutionContext.global,
      _ => ConfigFactory.empty(),
      tracerFactory)

  private val tracerFactory: () => Tracer = () => OpenTelemetry.noop().getTracer("test")

  private def newSpanRecordingImpl() =
    new DurableEvaluatorImpl[SpanRecordingDurableEvaluator.State, SpanRecordingDurableEvaluator](
      evaluationId,
      classOf[SpanRecordingDurableEvaluator],
      classOf[SpanRecordingDurableEvaluator.State],
      _ => new SpanRecordingDurableEvaluator,
      new RecorderProbe,
      serializer,
      ExecutionContext.global,
      _ => ConfigFactory.empty(),
      tracerFactory)

  private def contextWithSpan(spanId: String): OtelContext =
    OtelContext
      .root()
      .`with`(
        Span.wrap(
          SpanContext.create("0af7651916cd43dd8448eb211c80319c", spanId, TraceFlags.getSampled, TraceState.getDefault)))

  private def newConfiguredImpl(configFor: Subject => Config) =
    new DurableEvaluatorImpl[ConfiguredDurableEvaluator.State, ConfiguredDurableEvaluator](
      evaluationId,
      classOf[ConfiguredDurableEvaluator],
      classOf[ConfiguredDurableEvaluator.State],
      _ => new ConfiguredDurableEvaluator,
      new RecorderProbe,
      serializer,
      ExecutionContext.global,
      configFor,
      tracerFactory)

  private def trigger(interactionId: String = "interaction-1", sessionId: Option[String] = None) =
    new SpiEvaluator.Trigger(
      evaluationId,
      SpiEvaluator.TriggerSource.OnInteraction,
      new SpiEvaluator.Interaction(interactionId, "my-agent", None, sessionId))

  private def stepCommand(stepName: String, input: Option[BytesPayload] = None, telemetryContext: OtelContext = null) =
    new SpiWorkflow.StepCommand(stepName, input, SpiMetadata.empty, telemetryContext)

  private def await[T](future: Future[T]): T = Await.result(future, 3.seconds)

  private def decodeEnvelope(persistence: SpiWorkflow.Persistence): StateEnvelope = {
    persistence shouldBe an[SpiWorkflow.UpdateState]
    serializer.fromBytes(classOf[StateEnvelope], persistence.asInstanceOf[SpiWorkflow.UpdateState].newState)
  }

  "DurableEvaluatorImpl" should {

    "start the evaluation with the structured trigger and persist the subject envelope" in {
      val effect = await(newImpl().handleEvaluationStart(None, trigger(), null))

      effect shouldBe a[SpiWorkflow.CommandTransitionalEffect]
      val transitional = effect.asInstanceOf[SpiWorkflow.CommandTransitionalEffect]

      val envelope = decodeEnvelope(transitional.persistence)
      envelope.subject() shouldBe new SubjectData.Interaction("interaction-1", "my-agent", null, null)
      envelope.attributes() shouldBe util.Map.of()
      envelope.userState() shouldBe null // no state update in onEvaluation, subject still persisted

      transitional.transition shouldBe a[SpiWorkflow.StepTransition]
      transitional.transition.asInstanceOf[SpiWorkflow.StepTransition].stepName shouldBe "fetchTranscript"
    }

    "create the evaluator for the start with the telemetry context of the start" in {
      val key = ContextKey.named[String]("test")
      val telemetryContext = OtelContext.root().`with`(key, "evaluation-1")
      var startContexts = Vector.empty[Option[OtelContext]]
      val impl = newImpl(onCreate = context => startContexts :+= context)

      await(impl.handleEvaluationStart(None, trigger(), telemetryContext))

      startContexts.flatten.map(_.get(key)) should contain("evaluation-1")
    }

    "create the evaluator for a step with the telemetry context of the step" in {
      val key = ContextKey.named[String]("test")
      val telemetryContext = OtelContext.root().`with`(key, "evaluation-1")
      var stepContexts = Vector.empty[Option[OtelContext]]
      val impl = newImpl(onCreate = context => stepContexts :+= context)
      val started = await(impl.handleEvaluationStart(None, trigger(), null))
      val persistedState = started
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
        .persistence
        .asInstanceOf[SpiWorkflow.UpdateState]
        .newState
      stepContexts = Vector.empty

      await(impl.invokeStep(Some(persistedState), stepCommand("fetchTranscript", telemetryContext = telemetryContext)))

      stepContexts.flatten.map(_.get(key)) should contain("evaluation-1")
    }

    "make the span of the start and of a step current and the parent span of the tracing" in {
      val impl = newSpanRecordingImpl()
      val startContext = contextWithSpan("b7ad6b7169203331")
      val stepContext = contextWithSpan("00f067aa0ba902b7")

      val started = await(impl.handleEvaluationStart(None, trigger(), startContext))
      val persistedState = started
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
        .persistence
        .asInstanceOf[SpiWorkflow.UpdateState]
        .newState
      await(impl.invokeStep(Some(persistedState), stepCommand("recordStep", telemetryContext = stepContext)))

      val startSpan = Span.fromContext(startContext).getSpanContext
      val atStart = SpanRecordingDurableEvaluator.recorded(s"start:$evaluationId")
      atStart.current() shouldBe startSpan
      atStart.tracingParent().toScala shouldBe Some(startSpan)

      val stepSpan = Span.fromContext(stepContext).getSpanContext
      val inStep = SpanRecordingDurableEvaluator.recorded(s"step:$evaluationId")
      inStep.current() shouldBe stepSpan
      inStep.tracingParent().toScala shouldBe Some(stepSpan)
    }

    "pass the config for the evaluated agent on the context at the start and in a step" in {
      val impl =
        newConfiguredImpl {
          case interaction: Subject.Interaction =>
            ConfigFactory.parseString(s"""key = "${interaction.agentComponentId()}-config" """)
          case _: Subject.Workflow => ConfigFactory.empty()
        }
      val started = await(impl.handleEvaluationStart(None, trigger(), null))
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
      val startState = started.persistence.asInstanceOf[SpiWorkflow.UpdateState].newState

      // the step reports the value the start stored in the state and the value it reads itself
      val result = await(impl.invokeStep(Some(startState), stepCommand("finish")))
        .asInstanceOf[SpiWorkflow.StepTransitionalEffect]

      val outcome =
        serializer.fromBytes(classOf[Outcome], result.transition.asInstanceOf[SpiWorkflow.StepTransition].input.get)
      outcome.evaluation().explanation() shouldBe "my-agent-config at the start, my-agent-config in the step"
    }

    "ack a duplicate start without re-running the evaluation" in {
      val impl = newImpl()
      val started = await(impl.handleEvaluationStart(None, trigger(), null))
      val persistedState = started
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
        .persistence
        .asInstanceOf[SpiWorkflow.UpdateState]
        .newState

      val effect = await(impl.handleEvaluationStart(Some(persistedState), trigger(), null))
      effect shouldBe a[SpiWorkflow.ReadOnlyEffect]
    }

    "run a step that updates state and transitions with input" in {
      val impl = newImpl()
      val started = await(impl.handleEvaluationStart(None, trigger(), null))
      val persistedState = started
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
        .persistence
        .asInstanceOf[SpiWorkflow.UpdateState]
        .newState

      val result = await(impl.invokeStep(Some(persistedState), stepCommand("fetchTranscript")))

      result shouldBe a[SpiWorkflow.StepTransitionalEffect]
      val stepEffect = result.asInstanceOf[SpiWorkflow.StepTransitionalEffect]

      val envelope = decodeEnvelope(stepEffect.persistence)
      envelope.subject() shouldBe new SubjectData.Interaction("interaction-1", "my-agent", null, null)
      envelope.userState() should not be null

      val transition = stepEffect.transition.asInstanceOf[SpiWorkflow.StepTransition]
      transition.stepName shouldBe "judge"
      val instruction =
        serializer.fromBytes(classOf[TranscriptQualityEvaluator.JudgeInstruction], transition.input.get)
      instruction.minWords() shouldBe 5
    }

    "persist the session of the trigger and record it with the result" in {
      val recorder = new RecorderProbe
      val impl = newImpl(recorder)
      val started = await(impl.handleEvaluationStart(None, trigger(sessionId = Some("session-1")), null))
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
      decodeEnvelope(started.persistence).subject() shouldBe
      new SubjectData.Interaction("interaction-1", "my-agent", null, "session-1")
      val startState = started.persistence.asInstanceOf[SpiWorkflow.UpdateState].newState

      val fetched = await(impl.invokeStep(Some(startState), stepCommand("fetchTranscript")))
        .asInstanceOf[SpiWorkflow.StepTransitionalEffect]
      decodeEnvelope(fetched.persistence).subject() shouldBe
      new SubjectData.Interaction("interaction-1", "my-agent", null, "session-1")
      val fetchedState = fetched.persistence.asInstanceOf[SpiWorkflow.UpdateState].newState

      val outcomePayload = serializer.toBytes(Outcome.inconclusive("no verdict"))
      await(impl.invokeStep(Some(fetchedState), stepCommand(RecordStepName, Some(outcomePayload))))
      val (recordedTrigger, _) = recorder.recorded.value
      recordedTrigger.subject.asInstanceOf[SpiEvaluator.Interaction].sessionId shouldBe Some("session-1")
    }

    "complete the evaluation by transitioning to the built-in record step" in {
      val impl = newImpl()
      val started = await(impl.handleEvaluationStart(None, trigger(), null))
      val startState = started
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
        .persistence
        .asInstanceOf[SpiWorkflow.UpdateState]
        .newState
      val fetched = await(impl.invokeStep(Some(startState), stepCommand("fetchTranscript")))
        .asInstanceOf[SpiWorkflow.StepTransitionalEffect]
      val fetchedState = fetched.persistence.asInstanceOf[SpiWorkflow.UpdateState].newState
      val judgeInput = fetched.transition.asInstanceOf[SpiWorkflow.StepTransition].input

      val result = await(impl.invokeStep(Some(fetchedState), stepCommand("judge", judgeInput)))
        .asInstanceOf[SpiWorkflow.StepTransitionalEffect]

      val transition = result.transition.asInstanceOf[SpiWorkflow.StepTransition]
      transition.stepName shouldBe RecordStepName

      val outcome = serializer.fromBytes(classOf[Outcome], transition.input.get)
      outcome.kind() shouldBe Outcome.Kind.COMPLETED
      outcome.evaluation().passed() shouldBe true
    }

    "report inconclusive by transitioning to the built-in record step" in {
      val impl = newImpl()
      val started =
        await(impl.handleEvaluationStart(None, trigger(TranscriptQualityEvaluator.EMPTY_INTERACTION_ID), null))
      val startState = started
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
        .persistence
        .asInstanceOf[SpiWorkflow.UpdateState]
        .newState

      val result = await(impl.invokeStep(Some(startState), stepCommand("fetchTranscript")))
        .asInstanceOf[SpiWorkflow.StepTransitionalEffect]

      val transition = result.transition.asInstanceOf[SpiWorkflow.StepTransition]
      transition.stepName shouldBe RecordStepName

      val outcome = serializer.fromBytes(classOf[Outcome], transition.input.get)
      outcome.kind() shouldBe Outcome.Kind.INCONCLUSIVE
      outcome.reason() should include(TranscriptQualityEvaluator.EMPTY_INTERACTION_ID)
    }

    "run a step from an envelope that SDK 3.7 persisted and record its interaction subject" in {
      // SDK 3.7 persisted the interaction as flat fields and, through a getter, as a subject without a type tag
      val legacyEnvelopes = Seq(
        """{"triggerSource":"ON_INTERACTION","flowId":null,"agentComponentId":"my-agent","interactionId":"interaction-1",""" +
        """"userState":null,"userStateContentType":null,""" +
        """"subject":{"interactionId":"interaction-1","agentComponentId":"my-agent","flowId":null}}""",
        """{"triggerSource":"ON_INTERACTION","flowId":"flow-1","agentComponentId":"my-agent","interactionId":"interaction-1",""" +
        """"userState":null,"userStateContentType":null}""")

      legacyEnvelopes.foreach { json =>
        val recorder = new RecorderProbe
        val impl = newImpl(recorder)
        val legacyState =
          new BytesPayload(akka.util.ByteString(json), serializer.contentTypeFor(classOf[StateEnvelope]))

        val result = await(impl.invokeStep(Some(legacyState), stepCommand("fetchTranscript")))
          .asInstanceOf[SpiWorkflow.StepTransitionalEffect]
        result.transition.asInstanceOf[SpiWorkflow.StepTransition].stepName shouldBe "judge"
        val envelope = decodeEnvelope(result.persistence)
        envelope.subject().toSubject().asInstanceOf[Subject.Interaction].interactionId() shouldBe "interaction-1"
        envelope.subject().toSubject().asInstanceOf[Subject.Interaction].agentComponentId() shouldBe "my-agent"
        envelope.attributes() shouldBe util.Map.of()

        val outcomePayload = serializer.toBytes(Outcome.inconclusive("no verdict"))
        await(impl.invokeStep(Some(legacyState), stepCommand(RecordStepName, Some(outcomePayload))))
        val (recordedTrigger, _) = recorder.recorded.value
        recordedTrigger.subject.asInstanceOf[SpiEvaluator.Interaction].interactionId shouldBe "interaction-1"
        recordedTrigger.subject.asInstanceOf[SpiEvaluator.Interaction].sessionId shouldBe None
        recordedTrigger.attributes shouldBe Map.empty
      }
    }

    "give the evaluator unmodifiable attributes" in {
      val attributes = new util.HashMap[String, String](util.Map.of("interactionIds", "i1,i2"))
      val context = new DurableEvaluatorImpl.EvaluationContextImpl(
        evaluationId,
        new Subject.Workflow("workflow-1", "order-workflow"),
        attributes,
        ConfigFactory.empty(),
        None,
        tracerFactory)

      context.attributes() shouldBe util.Map.of("interactionIds", "i1,i2")
      an[UnsupportedOperationException] should be thrownBy context.attributes().put("x", "y")
    }

    "persist a workflow subject with the attributes and record the trigger with them" in {
      val recorder = new RecorderProbe
      val impl = newImpl(recorder)
      val manualTrigger = new SpiEvaluator.Trigger(
        evaluationId,
        SpiEvaluator.TriggerSource.Manual,
        new SpiEvaluator.Workflow("workflow-1", "order-workflow"),
        Map("interactionIds" -> "i1,i2"))
      val started = await(impl.handleEvaluationStart(None, manualTrigger, null))
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
      val envelope = decodeEnvelope(started.persistence)
      envelope.triggerSource() shouldBe TriggerSource.MANUAL
      envelope.subject() shouldBe new SubjectData.Workflow("workflow-1", "order-workflow")
      envelope.attributes() shouldBe util.Map.of("interactionIds", "i1,i2")

      val startState = started.persistence.asInstanceOf[SpiWorkflow.UpdateState].newState
      val outcomePayload = serializer.toBytes(Outcome.inconclusive("no verdict"))
      await(impl.invokeStep(Some(startState), stepCommand(RecordStepName, Some(outcomePayload))))

      val (recordedTrigger, _) = recorder.recorded.value
      recordedTrigger.source shouldBe SpiEvaluator.TriggerSource.Manual
      recordedTrigger.subject.asInstanceOf[SpiEvaluator.Workflow].workflowId shouldBe "workflow-1"
      recordedTrigger.subject.asInstanceOf[SpiEvaluator.Workflow].workflowComponentId shouldBe "order-workflow"
      recordedTrigger.attributes shouldBe Map("interactionIds" -> "i1,i2")
    }

    "record the outcome via the SPI recorder and delete the instance in the built-in record step" in {
      val recorder = new RecorderProbe
      val impl = newImpl(recorder)
      // the record step rebuilds the trigger from the envelope persisted on start
      val started = await(impl.handleEvaluationStart(None, trigger(), null))
      val startState = started
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
        .persistence
        .asInstanceOf[SpiWorkflow.UpdateState]
        .newState
      val outcomePayload = serializer.toBytes(Outcome.inconclusive("no verdict"))

      val result = await(impl.invokeStep(Some(startState), stepCommand(RecordStepName, Some(outcomePayload))))
        .asInstanceOf[SpiWorkflow.StepTransitionalEffect]

      result.persistence shouldBe SpiWorkflow.NoPersistence
      result.transition shouldBe SpiWorkflow.Delete

      val (recordedTrigger, recordedResult) = recorder.recorded.value
      recordedTrigger.id shouldBe evaluationId
      recordedTrigger.source shouldBe SpiEvaluator.TriggerSource.OnInteraction
      recordedTrigger.subject.asInstanceOf[SpiEvaluator.Interaction].interactionId shouldBe "interaction-1"
      recordedResult shouldBe a[spi.SpiEvaluator.InconclusiveResult]
      recordedResult.asInstanceOf[spi.SpiEvaluator.InconclusiveResult].reason shouldBe "no verdict"
    }

    "record a not applicable outcome via the SPI recorder" in {
      val recorder = new RecorderProbe
      val impl = newImpl(recorder)
      val started = await(impl.handleEvaluationStart(None, trigger(), null))
      val startState = started
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
        .persistence
        .asInstanceOf[SpiWorkflow.UpdateState]
        .newState
      val outcomePayload = serializer.toBytes(Outcome.notApplicable("no tool call"))

      await(impl.invokeStep(Some(startState), stepCommand(RecordStepName, Some(outcomePayload))))

      val (_, recordedResult) = recorder.recorded.value
      recordedResult.asInstanceOf[spi.SpiEvaluator.NotApplicableResult].reason shouldBe "no tool call"
    }

    "record a completed outcome with its evaluations" in {
      val recorder = new RecorderProbe
      val impl = newImpl(recorder)
      val started = await(impl.handleEvaluationStart(None, trigger(), null))
      val startState = started
        .asInstanceOf[SpiWorkflow.CommandTransitionalEffect]
        .persistence
        .asInstanceOf[SpiWorkflow.UpdateState]
        .newState
      val fetched = await(impl.invokeStep(Some(startState), stepCommand("fetchTranscript")))
        .asInstanceOf[SpiWorkflow.StepTransitionalEffect]
      val fetchedState = fetched.persistence.asInstanceOf[SpiWorkflow.UpdateState].newState
      val judgeInput = fetched.transition.asInstanceOf[SpiWorkflow.StepTransition].input
      val judged = await(impl.invokeStep(Some(fetchedState), stepCommand("judge", judgeInput)))
        .asInstanceOf[SpiWorkflow.StepTransitionalEffect]
      val recordInput = judged.transition.asInstanceOf[SpiWorkflow.StepTransition].input

      await(impl.invokeStep(Some(fetchedState), stepCommand(RecordStepName, recordInput)))

      val (recordedTrigger, recordedResult) = recorder.recorded.value
      recordedTrigger.id shouldBe evaluationId
      val completed = recordedResult.asInstanceOf[spi.SpiEvaluator.CompletedResult]
      completed.evaluation.passed shouldBe true
    }

    "reject all commands, command handling is built in" in {
      val command = new SpiEntity.Command(
        "someUserCommand",
        None,
        sequenceNumber = 0L,
        isDeleted = false,
        metadata = SpiMetadata.empty,
        telemetryContext = null)
      val failure = newImpl().handleCommand(None, command).failed
      await(failure) shouldBe an[IllegalArgumentException]
    }

    "derive the workflow configuration from the evaluator settings" in {
      val config = newImpl().configuration

      config.workflowTimeout shouldBe Some(10.minutes)
      config.defaultStepRecoverStrategy.get.maxRetries shouldBe 2
      // retries exhausted or evaluation timeout: fail over to the record step, so every
      // evaluation terminates with a recorded outcome
      config.defaultStepRecoverStrategy.get.failoverTo.stepName shouldBe RecordStepName
      config.failoverRecoverStrategy.get.failoverTo.stepName shouldBe RecordStepName
      val failoverOutcome =
        serializer.fromBytes(classOf[Outcome], config.failoverRecoverStrategy.get.failoverTo.input.get)
      failoverOutcome.kind() shouldBe Outcome.Kind.FAILED
    }

    "retry the record step forever" in {
      val config = newImpl().configuration

      // recording is idempotent, a transient failure must never fail over (which would overwrite
      // the actual outcome) nor give up and leave the evaluation unrecorded
      val recordStepStrategy = config.stepConfigs(RecordStepName).recoveryStrategy.get
      recordStepStrategy.maxRetries shouldBe Int.MaxValue

      // same for the failover record step running after an evaluation timeout
      config.failoverRecoverStrategy.get.maxRetries shouldBe Int.MaxValue
    }
  }
}
