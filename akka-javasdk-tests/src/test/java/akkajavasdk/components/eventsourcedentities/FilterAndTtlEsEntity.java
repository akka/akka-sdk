/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.eventsourcedentities;

import akka.Done;
import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.EnableReplicationFilter;
import akka.javasdk.eventsourcedentity.EventSourcedEntity;
import akka.javasdk.eventsourcedentity.ReplicationFilter;
import java.time.Duration;
import java.util.List;
import java.util.Set;

// emptyState() is not overridden, so the state of a new entity is null
@Component(id = "filter-and-ttl-es-entity")
@EnableReplicationFilter
public class FilterAndTtlEsEntity
    extends EventSourcedEntity<FilterAndTtlEsEntity.State, FilterAndTtlEsEntity.Event> {

  public record State(String value) {}

  public sealed interface Event {}

  public record ValueSet(String value) implements Event {}

  private static final Duration TTL = Duration.ofDays(1);

  public Effect<Done> setValue(String value) {
    return effects().persist(new ValueSet(value)).thenReply(__ -> Done.getInstance());
  }

  public Effect<Done> setValueWithExpiry(String value) {
    return effects()
        .persist(new ValueSet(value))
        .expireAfter(TTL)
        .thenReply(__ -> Done.getInstance());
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

  // equal to an empty filter by value, but not the same instance
  public Effect<Done> replicateToNoRegions() {
    return effects()
        .updateReplicationFilter(ReplicationFilter.includeRegions(Set.of()))
        .thenReply(__ -> Done.getInstance());
  }

  public Effect<Done> replicateToWithExpiry(String region) {
    return effects()
        .updateReplicationFilter(ReplicationFilter.includeRegion(region))
        .expireAfter(TTL)
        .thenReply(__ -> Done.getInstance());
  }

  public Effect<Done> persistNoEventsWithExpiry() {
    return effects().persistAll(List.of()).expireAfter(TTL).thenReply(__ -> Done.getInstance());
  }

  public Effect<Done> setValueAndDelete(String value) {
    return effects()
        .persist(new ValueSet(value))
        .deleteEntity()
        .thenReply(__ -> Done.getInstance());
  }

  public Effect<Done> setValueAndDeleteWithExpiry(String value) {
    return effects()
        .persist(new ValueSet(value))
        .deleteEntity()
        .expireAfter(TTL)
        .thenReply(__ -> Done.getInstance());
  }

  public Effect<Done> setValueWithExpiryAndDelete(String value) {
    return effects()
        .persist(new ValueSet(value))
        .expireAfter(TTL)
        .deleteEntity()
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
