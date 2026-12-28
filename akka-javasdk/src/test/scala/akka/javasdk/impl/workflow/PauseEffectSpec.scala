/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.workflow

import java.util.Optional

import scala.concurrent.duration.DurationInt

import akka.javasdk.impl.workflow.WorkflowEffects.BinaryCommandHandler
import akka.javasdk.impl.workflow.WorkflowEffects.NoPersistence
import akka.javasdk.impl.workflow.WorkflowEffects.PauseTransition
import akka.javasdk.impl.workflow.WorkflowEffects.Transition
import akka.javasdk.impl.workflow.WorkflowEffects.UpdateState
import akka.javasdk.impl.workflow.WorkflowEffects.WorkflowEffectImpl.TransitionalEffectImpl
import akka.javasdk.impl.workflow.WorkflowEffects.WorkflowStepEffectImpl
import akka.javasdk.testmodels.workflow.PauseTimeoutWorkflow
import akka.javasdk.workflow.Workflow
import org.scalatest.Assertion
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class PauseEffectSpec extends AnyWordSpec with Matchers {

  private val settings = new PauseTimeoutWorkflow().settingsWithHandlerAndInput()

  private def effects = WorkflowEffects.createEffectBuilder[String]()
  private def stepEffects = WorkflowEffects.createStepEffectBuilder[String]()

  private def assertPause(transition: Transition, expectedReason: Option[String]): Assertion =
    transition match {
      case PauseTransition(reason, Some(pauseSettings)) =>
        reason shouldBe expectedReason
        pauseSettings.duration shouldBe 5.seconds
        pauseSettings.timeoutHandler should matchPattern { case BinaryCommandHandler(_, 42) => }

      case other => fail(s"Unexpected transition [$other]")
    }

  "The effect builder" should {

    "pause the workflow with a reason, a timeout and a handler" in {
      effects.pause(settings) match {
        case TransitionalEffectImpl(persistence, transition) =>
          persistence shouldBe NoPersistence
          assertPause(transition, Some("waiting"))

        case other => fail(s"Unexpected effect [$other]")
      }
    }

    "update the state and pause the workflow with a reason, a timeout and a handler" in {
      effects.updateState("new").pause(settings) match {
        case TransitionalEffectImpl(persistence, transition) =>
          persistence shouldBe UpdateState("new")
          assertPause(transition, Some("waiting"))

        case other => fail(s"Unexpected effect [$other]")
      }
    }

    "pause the workflow without a reason" in {
      val settingsWithoutReason =
        new Workflow.PauseSettings(Optional.empty(), settings.timeout(), settings.timeoutHandler())

      effects.pause(settingsWithoutReason) match {
        case TransitionalEffectImpl(persistence, transition) =>
          persistence shouldBe NoPersistence
          assertPause(transition, None)

        case other => fail(s"Unexpected effect [$other]")
      }
    }
  }

  "The pause settings" should {

    "reject a null reason" in {
      val exception = the[NullPointerException] thrownBy
        new Workflow.PauseSettings(null, settings.timeout(), settings.timeoutHandler())

      exception.getMessage shouldBe "reason"
    }
  }

  "The step effect builder" should {

    "pause the workflow with a reason, a timeout and a handler" in {
      stepEffects.thenPause(settings) match {
        case WorkflowStepEffectImpl(persistence, transition) =>
          persistence shouldBe NoPersistence
          assertPause(transition, Some("waiting"))

        case other => fail(s"Unexpected effect [$other]")
      }
    }

    "update the state and pause the workflow with a reason, a timeout and a handler" in {
      stepEffects.updateState("new").thenPause(settings) match {
        case WorkflowStepEffectImpl(persistence, transition) =>
          persistence shouldBe UpdateState("new")
          assertPause(transition, Some("waiting"))

        case other => fail(s"Unexpected effect [$other]")
      }
    }
  }
}
