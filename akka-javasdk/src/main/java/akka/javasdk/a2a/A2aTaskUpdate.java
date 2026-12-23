/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.a2a;

import java.util.Map;
import java.util.Objects;

/** A change of a task, sent to a caller that follows the task. */
public sealed interface A2aTaskUpdate {

  /**
   * A new status of the task.
   *
   * @param metadata plain JSON values: strings, numbers, booleans, null, and maps and lists of
   *     those
   */
  record StatusUpdate(A2aTask.Status status, Map<String, Object> metadata)
      implements A2aTaskUpdate {

    public StatusUpdate {
      Objects.requireNonNull(status, "status");
      Objects.requireNonNull(metadata, "metadata");
    }
  }

  /**
   * A new or changed artifact of the task, or a chunk of one.
   *
   * @param append true when the parts add to the artifact with the same id sent before
   * @param lastChunk true for the last chunk of the artifact
   * @param metadata plain JSON values: strings, numbers, booleans, null, and maps and lists of
   *     those
   */
  record ArtifactUpdate(
      A2aTask.Artifact artifact, boolean append, boolean lastChunk, Map<String, Object> metadata)
      implements A2aTaskUpdate {

    public ArtifactUpdate {
      Objects.requireNonNull(artifact, "artifact");
      Objects.requireNonNull(metadata, "metadata");
    }
  }

  /** A new status, without metadata. */
  static A2aTaskUpdate status(A2aTask.Status status) {
    return new StatusUpdate(status, Map.of());
  }

  /** A complete artifact, without metadata. */
  static A2aTaskUpdate artifact(A2aTask.Artifact artifact) {
    return new ArtifactUpdate(artifact, false, true, Map.of());
  }
}
