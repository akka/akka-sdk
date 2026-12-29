/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.keyvalueentity

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

import akka.javasdk.impl.ComponentDescriptor
import akka.javasdk.impl.Settings
import akka.javasdk.impl.serialization.Serializer
import akka.javasdk.testmodels.keyvalueentity.ReplicationFilterKvEntity
import akka.runtime.sdk.spi.RegionInfo
import akka.runtime.sdk.spi.SpiEntity
import akka.runtime.sdk.spi.SpiEventSourcedEntity
import akka.runtime.sdk.spi.SpiMetadata
import io.opentelemetry.api.OpenTelemetry
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class KeyValueEntityImplSpec extends AnyWordSpec with Matchers {

  private val serializer = new Serializer

  private val impl = new KeyValueEntityImpl[String, ReplicationFilterKvEntity](
    Settings(None),
    () => OpenTelemetry.noop().getTracer("test"),
    "replication-filter-kv",
    "entity-1",
    serializer,
    ComponentDescriptor.descriptorFor(classOf[ReplicationFilterKvEntity], serializer),
    classOf[String],
    new RegionInfo("", () => Set.empty),
    _ => new ReplicationFilterKvEntity)

  private def handle(state: String, commandName: String, payload: Option[Any] = None): SpiEventSourcedEntity.Effect = {
    val command = new SpiEntity.Command(
      commandName,
      payload.map(serializer.toBytes),
      sequenceNumber = 0L,
      isDeleted = false,
      metadata = SpiMetadata.empty,
      telemetryContext = null)
    Await.result(impl.handleCommand(state, command), 3.seconds)
  }

  "The key value entity" should {

    "send a replication filter change without a state update as a write of the current state" in {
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

    "send a replication filter change on a new entity with its null state" in {
      handle(null, "ReplicateTo", Some("region-a")) match {
        case persist: SpiEventSourcedEntity.PersistEffect =>
          persist.events shouldBe empty
          persist.updatedState shouldBe null
        case other => fail(s"Expected a PersistEffect, got $other")
      }
    }

    "send an empty replication filter without a state update as a reply" in {
      handle("current", "ReplicateToNoRegions") shouldBe a[SpiEventSourcedEntity.ReplyEffect]
    }
  }
}
