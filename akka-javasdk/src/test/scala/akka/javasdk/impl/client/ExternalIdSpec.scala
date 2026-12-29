/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.client

import scala.concurrent.ExecutionContext

import akka.javasdk.impl.serialization.Serializer
import io.opentelemetry.api.baggage.Baggage
import io.opentelemetry.context.{ Context => OtelContext }
import org.scalatest.OptionValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ExternalIdSpec extends AnyWordSpec with Matchers with OptionValues {

  private def agentClient(telemetryContext: Option[OtelContext]): AgentClientImpl =
    AgentClientImpl(null, new Serializer, None, Map.empty, "session-1", telemetryContext)(ExecutionContext.global, null)

  private def autonomousAgentClient(telemetryContext: Option[OtelContext]): AutonomousAgentClientImpl =
    new AutonomousAgentClientImpl("agent-1", "coordinator", null, None, new Serializer, None, telemetryContext)(
      ExecutionContext.global,
      null)

  // The baggage header of the calls that the client makes.
  private def baggageHeader(client: akka.javasdk.client.AgentClientInSession): Option[String] =
    client
      .asInstanceOf[AgentClientImpl]
      .callMetadata
      .flatMap(_.asInstanceOf[akka.javasdk.impl.MetadataImpl].getScala("baggage"))

  // The external id that the client sends to the runtime.
  private def runtimeExternalId(client: akka.javasdk.client.AutonomousAgentClient): Option[String] =
    client.asInstanceOf[AutonomousAgentClientImpl].runtimeContext.flatMap(ExternalId.get)

  "ExternalId.set" should {

    "put the external id in the baggage and keep the other baggage" in {
      val context = OtelContext.root().`with`(Baggage.builder().put("akka.flow.id", "flow-1").build())

      val withExternalId = ExternalId.set(Some(context), "call-1")

      ExternalId.get(withExternalId).value shouldBe "call-1"
      Baggage.fromContext(withExternalId).getEntryValue("akka.flow.id") shouldBe "flow-1"
    }

    "keep an external id that the context already carries" in {
      val context = OtelContext.root().`with`(Baggage.builder().put("akka.external.id", "call-1").build())

      ExternalId.get(ExternalId.set(Some(context), "call-2")).value shouldBe "call-1"
    }

    "reject a null, empty or too long external id, and an external id with the null character" in {
      intercept[NullPointerException](ExternalId.set(None, null))
      intercept[IllegalArgumentException](ExternalId.set(None, ""))
      intercept[IllegalArgumentException](ExternalId.set(None, "x" * 257))
      intercept[IllegalArgumentException](ExternalId.set(None, "call\u0000-1"))
      ExternalId.set(None, "x" * 256)
    }
  }

  "AgentClientInSession.withExternalId" should {

    "send the external id in the baggage of its calls" in {
      baggageHeader(agentClient(None).withExternalId("call-1")).value shouldBe "akka.external.id=call-1"
    }

    "keep an external id that the telemetry context already carries" in {
      val context = OtelContext.root().`with`(Baggage.builder().put("akka.external.id", "call-1").build())

      baggageHeader(agentClient(Some(context)).withExternalId("call-2")).value shouldBe "akka.external.id=call-1"
    }

    "replace the external id of an earlier call" in {
      val client = agentClient(None).withExternalId("call-1").withExternalId("call-2")

      baggageHeader(client).value shouldBe "akka.external.id=call-2"
    }

    "keep an external id that the telemetry context already carries on a second call" in {
      val context = OtelContext.root().`with`(Baggage.builder().put("akka.external.id", "call-1").build())
      val client = agentClient(Some(context)).withExternalId("call-2").withExternalId("call-3")

      baggageHeader(client).value shouldBe "akka.external.id=call-1"
    }

    "leave the client it is called on without an external id" in {
      val client = agentClient(None)
      client.withExternalId("call-1")

      baggageHeader(client) shouldBe None
    }
  }

  "AutonomousAgentClient.withExternalId" should {

    "send the external id to the runtime" in {
      runtimeExternalId(autonomousAgentClient(None).withExternalId("call-1")).value shouldBe "call-1"
    }

    "keep an external id that the telemetry context already carries" in {
      val context = OtelContext.root().`with`(Baggage.builder().put("akka.external.id", "call-1").build())

      runtimeExternalId(autonomousAgentClient(Some(context)).withExternalId("call-2")).value shouldBe "call-1"
    }

    "replace the external id of an earlier call" in {
      val client = autonomousAgentClient(None).withExternalId("call-1").withExternalId("call-2")

      runtimeExternalId(client).value shouldBe "call-2"
    }

    "keep an external id that the telemetry context already carries on a second call" in {
      val context = OtelContext.root().`with`(Baggage.builder().put("akka.external.id", "call-1").build())
      val client = autonomousAgentClient(Some(context)).withExternalId("call-2").withExternalId("call-3")

      runtimeExternalId(client).value shouldBe "call-1"
    }

    "leave the client it is called on without an external id" in {
      val client = autonomousAgentClient(None)
      client.withExternalId("call-1")

      runtimeExternalId(client) shouldBe None
    }
  }
}
