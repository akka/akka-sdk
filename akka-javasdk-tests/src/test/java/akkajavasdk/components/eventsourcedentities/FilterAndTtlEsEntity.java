/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.eventsourcedentities;

import akka.Done;
import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.EnableReplicationFilter;
import akka.javasdk.eventsourcedentity.EventSourcedEntity;
import akka.javasdk.eventsourcedentity.ReplicationFilter;
import java.util.List;

// emptyState() is not overridden, so the state of a new entity is null
@Component(id = "filter-and-ttl-es-entity")
@EnableReplicationFilter
public class FilterAndTtlEsEntity
    extends EventSourcedEntity<FilterAndTtlEsEntity.State, FilterAndTtlEsEntity.Event> {

  public record State(String value) {}

  public sealed interface Event {}

  public record ValueSet(String value) implements Event {}

  public Effect<Done> setValue(String value) {
    return effects().persist(new ValueSet(value)).thenReply(__ -> Done.getInstance());
  }

  public Effect<Done> replicateTo(String region) {
    return effects()
        .updateReplicationFilter(ReplicationFilter.includeRegion(region))
        .thenReply(__ -> Done.getInstance());
  }

  public Effect<Done> persistNoEventsAndReplicateTo(String region) {
    return effects()
        .persistAll(List.of())
        .updateReplicationFilter(ReplicationFilter.includeRegion(region))
        .thenReply(__ -> Done.getInstance());
  }

  public ReadOnlyEffect<Long> sequenceNumber() {
    return effects().reply(commandContext().sequenceNumber());
  }

  @Override
  public State applyEvent(Event event) {
    return switch (event) {
      case ValueSet set -> new State(set.value());
    };
  }
}
