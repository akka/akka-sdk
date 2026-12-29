/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testmodels.eventsourcedentity;

import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.EnableReplicationFilter;
import akka.javasdk.eventsourcedentity.EventSourcedEntity;
import akka.javasdk.eventsourcedentity.ReplicationFilter;
import java.util.Set;

@Component(id = "replication-filter-es")
@EnableReplicationFilter
public class ReplicationFilterEsEntity
    extends EventSourcedEntity<String, ReplicationFilterEsEntity.Event> {

  public sealed interface Event {}

  public record ValueSet(String value) implements Event {}

  public Effect<String> replicateTo(String region) {
    return effects()
        .updateReplicationFilter(ReplicationFilter.includeRegion(region))
        .thenReply(__ -> "done");
  }

  // equal to an empty filter by value, but not the same instance
  public Effect<String> replicateToNoRegions() {
    return effects()
        .updateReplicationFilter(ReplicationFilter.includeRegions(Set.of()))
        .thenReply(__ -> "done");
  }

  @Override
  public String applyEvent(Event event) {
    return switch (event) {
      case ValueSet set -> set.value();
    };
  }
}
