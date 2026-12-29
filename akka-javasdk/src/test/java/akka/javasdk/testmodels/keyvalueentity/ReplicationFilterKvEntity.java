/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testmodels.keyvalueentity;

import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.EnableReplicationFilter;
import akka.javasdk.keyvalueentity.KeyValueEntity;
import akka.javasdk.keyvalueentity.ReplicationFilter;
import java.util.Set;

@Component(id = "replication-filter-kv")
@EnableReplicationFilter
public class ReplicationFilterKvEntity extends KeyValueEntity<String> {

  public Effect<String> replicateTo(String region) {
    return effects()
        .updateReplicationFilter(ReplicationFilter.includeRegion(region))
        .thenReply("done");
  }

  // equal to an empty filter by value, but not the same instance
  public Effect<String> replicateToNoRegions() {
    return effects()
        .updateReplicationFilter(ReplicationFilter.includeRegions(Set.of()))
        .thenReply("done");
  }
}
