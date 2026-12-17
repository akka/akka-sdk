/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.keyvalueentities;

import akka.Done;
import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.EnableReplicationFilter;
import akka.javasdk.keyvalueentity.KeyValueEntity;
import akka.javasdk.keyvalueentity.ReplicationFilter;
import java.time.Duration;
import java.util.Optional;

@Component(id = "filter-and-ttl-kv-entity")
@EnableReplicationFilter
public class FilterAndTtlKvEntity extends KeyValueEntity<FilterAndTtlKvEntity.State> {

  public record State(String value) {}

  private static final Duration TTL = Duration.ofDays(1);

  public Effect<Done> setValue(String value) {
    return effects().updateState(new State(value)).thenReply(Done.getInstance());
  }

  public Effect<Done> replicateTo(String region) {
    return effects()
        .updateReplicationFilter(ReplicationFilter.includeRegion(region))
        .thenReply(Done.getInstance());
  }

  public Effect<Done> delete() {
    return effects().deleteEntity().thenReply(Done.getInstance());
  }

  public ReadOnlyEffect<Optional<String>> getValue() {
    return effects().reply(Optional.ofNullable(currentState()).map(State::value));
  }

  public Effect<Done> restart() {
    throw new RuntimeException("Forceful restarting entity!");
  }

  public Effect<Done> setValueWithExpiry(String value) {
    return effects().updateState(new State(value)).expireAfter(TTL).thenReply(Done.getInstance());
  }

  public Effect<Done> replicateToWithExpiry(String region) {
    return effects()
        .updateReplicationFilter(ReplicationFilter.includeRegion(region))
        .expireAfter(TTL)
        .thenReply(Done.getInstance());
  }

  public Effect<Done> deleteWithExpiry() {
    return effects().deleteEntity().expireAfter(TTL).thenReply(Done.getInstance());
  }
}
