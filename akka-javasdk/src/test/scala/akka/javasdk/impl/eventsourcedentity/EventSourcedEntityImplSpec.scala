/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.eventsourcedentity

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

import akka.javasdk.impl.ComponentDescriptor
import akka.javasdk.impl.EntityExceptions.EntityException
import akka.javasdk.impl.serialization.Serializer
import akka.javasdk.testmodels.eventsourcedentity.ReplicationFilterEsEntity
import akka.runtime.sdk.spi.RegionInfo
import akka.runtime.sdk.spi.SpiEntity
import akka.runtime.sdk.spi.SpiEventSourcedEntity
import akka.runtime.sdk.spi.SpiMetadata
import io.opentelemetry.api.OpenTelemetry
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class EventSourcedEntityImplSpec extends AnyWordSpec with Matchers {

  private val serializer = new Serializer

  private val impl = new EventSourcedEntityImpl[String, ReplicationFilterEsEntity.Event, ReplicationFilterEsEntity](
    () => OpenTelemetry.noop().getTracer("test"),
    "replication-filter-es",
    "entity-1",
    serializer,
    ComponentDescriptor.descriptorFor(classOf[ReplicationFilterEsEntity], serializer),
    classOf[String],
    new RegionInfo("", () => Set.empty),
    Seq.empty,
    _ => new ReplicationFilterEsEntity)

  private def command(commandName: String, payload: Option[Any]) =
    new SpiEntity.Command(
      commandName,
      payload.map(serializer.toBytes),
      sequenceNumber = 1L,
      isDeleted = false,
      metadata = SpiMetadata.empty,
      telemetryContext = null)

  private def handle(state: String, commandName: String, payload: Option[Any] = None): SpiEventSourcedEntity.Effect =
    Await.result(impl.handleCommand(state, command(commandName, payload)), 3.seconds)

  "The event sourced entity" should {

    "send a replication filter change without events as a write of the current state" in {
      handle("current", "ReplicateTo", Some("region-a")) match {
        case persist: SpiEventSourcedEntity.PersistEffect =>
          persist.events shouldBe empty
          persist.updatedState shouldBe "current"
          persist.deleteEntity shouldBe false
          persist.replicationFilter.addRegions shouldBe Set("region-a")
          persist.ttl shouldBe None
        case other => fail(s"Expected a PersistEffect, got $other")
      }
    }

    "reject a replication filter change without events when the state is null" in {
      val exception = intercept[EntityException] {
        impl.handleCommand(null, command("ReplicateTo", Some("region-a")))
      }
      exception.getMessage should include(
        "The state of the entity is null, so the replication filter cannot be changed without persisting an event.")
    }

    "send an empty replication filter without events as a reply, also when the state is null" in {
      handle(null, "ReplicateToNoRegions") shouldBe a[SpiEventSourcedEntity.ReplyEffect]
    }
  }
}
