/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.workflow

import java.time.Duration
import java.util.Optional

import scala.concurrent.duration.DurationInt

import akka.javasdk.impl.ComponentDescriptor
import akka.javasdk.impl.serialization.Serializer
import akka.javasdk.impl.workflow.WorkflowEffects.BinaryCommandHandler
import akka.javasdk.impl.workflow.WorkflowEffects.DeleteTransition
import akka.javasdk.impl.workflow.WorkflowEffects.EndTransition
import akka.javasdk.impl.workflow.WorkflowEffects.NoPersistence
import akka.javasdk.impl.workflow.WorkflowEffects.PauseTransition
import akka.javasdk.impl.workflow.WorkflowEffects.StepTransition
import akka.javasdk.impl.workflow.WorkflowEffects.UpdateState
import akka.javasdk.impl.workflow.WorkflowEffects.WorkflowTimeoutEffectImpl.TimeoutErrorEffectImpl
import akka.javasdk.impl.workflow.WorkflowEffects.WorkflowTimeoutEffectImpl.TransitionEffectImpl
import akka.javasdk.testmodels.workflow.PauseTimeoutWorkflow
import akka.javasdk.workflow.Workflow.CommandHandler.NoArgTimeoutHandler
import akka.javasdk.workflow.Workflow.CommandHandler.OneArgTimeoutHandler
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class TimeoutEffectSpec extends AnyWordSpec with Matchers {

  private val workflow = new PauseTimeoutWorkflow
  private val workflowClass = Some(classOf[PauseTimeoutWorkflow])

  private def effects = WorkflowEffects.createTimeoutEffectBuilder[String]()

  "The timeout effect builder" should {

    "end the workflow" in {
      effects.thenEnd() shouldBe TransitionEffectImpl(NoPersistence, EndTransition.noReason)
      effects.thenEnd("done") shouldBe TransitionEffectImpl(NoPersistence, EndTransition.withReason("done"))
    }

    "delete the workflow" in {
      effects.thenDelete() shouldBe TransitionEffectImpl(NoPersistence, DeleteTransition.noReason)
      effects.thenDelete("done") shouldBe TransitionEffectImpl(NoPersistence, DeleteTransition.withReason("done"))
    }

    "pause the workflow" in {
      effects.thenPause() shouldBe TransitionEffectImpl(NoPersistence, PauseTransition.noReason)
      effects.thenPause("waiting") shouldBe TransitionEffectImpl(NoPersistence, PauseTransition.withReason("waiting"))
    }

    "pause the workflow again with a reason, a timeout and a handler" in {
      workflow.pauseAgainOnTimeout() match {
        case TransitionEffectImpl(NoPersistence, PauseTransition(reason, Some(settings))) =>
          reason shouldBe Some("waiting")
          settings.duration shouldBe 5.seconds
          settings.timeoutHandler should matchPattern { case BinaryCommandHandler(_, 42) => }

        case other => fail(s"Unexpected effect [$other]")
      }
    }

    "transition to a step" in {
      workflow.transitionOnTimeout() shouldBe
      TransitionEffectImpl(NoPersistence, StepTransition("step", None, workflowClass))
    }

    "update the state and transition to a step with input" in {
      workflow.transitionWithInputOnTimeout() shouldBe
      TransitionEffectImpl(UpdateState("expired"), StepTransition("stepWithInput", Some("abc"), workflowClass))
    }

    "fail with an error" in {
      effects.error("not now") shouldBe TimeoutErrorEffectImpl("not now")
    }

    "reject empty reasons" in {
      an[IllegalArgumentException] should be thrownBy effects.thenEnd("")
      an[IllegalArgumentException] should be thrownBy effects.thenPause("")
      an[IllegalArgumentException] should be thrownBy effects.thenDelete("")
    }
  }

  "Component discovery" should {

    "find public timeout handlers" in {
      val descriptor = ComponentDescriptor.descriptorFor(classOf[PauseTimeoutWorkflow], new Serializer)

      (descriptor.methodInvokers.keySet should contain).allOf("EndOnTimeout", "UpdateOnTimeout")
    }
  }

  "The pause settings builder" should {

    "accept a timeout handler" in {
      val settings = workflow.settingsWithHandler()

      settings.reason() shouldBe Optional.of("waiting")
      settings.timeout() shouldBe Duration.ofSeconds(5)
      settings.timeoutHandler() shouldBe a[NoArgTimeoutHandler]
    }

    "accept a timeout handler with input" in {
      workflow.settingsWithHandlerAndInput().timeoutHandler() match {
        case handler: OneArgTimeoutHandler => handler.input() shouldBe 42
        case other                         => fail(s"Unexpected handler [$other]")
      }
    }
  }
}
