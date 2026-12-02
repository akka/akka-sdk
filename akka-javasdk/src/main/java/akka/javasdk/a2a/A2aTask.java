/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.a2a;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The state of a task of an A2A endpoint. The caller reads the current state with the task id.
 *
 * @param metadata plain JSON values: strings, numbers, booleans, null, and maps and lists of those
 */
public record A2aTask(
    String taskId,
    String contextId,
    Status status,
    List<Artifact> artifacts,
    Map<String, Object> metadata)
    implements A2aResponse {

  public A2aTask {
    Objects.requireNonNull(taskId, "taskId");
    Objects.requireNonNull(contextId, "contextId");
    Objects.requireNonNull(status, "status");
    Objects.requireNonNull(artifacts, "artifacts");
    Objects.requireNonNull(metadata, "metadata");
  }

  /** The state of a task. */
  public enum State {
    SUBMITTED,
    WORKING,
    INPUT_REQUIRED,
    AUTH_REQUIRED,
    COMPLETED,
    FAILED,
    CANCELED,
    REJECTED
  }

  /**
   * The status of a task.
   *
   * @param message the parts of the status message, empty for a status without a message
   */
  public record Status(State state, List<A2aPart> message) {

    public Status {
      Objects.requireNonNull(state, "state");
      Objects.requireNonNull(message, "message");
    }
  }

  /** An output of a task. */
  public record Artifact(String artifactId, Optional<String> name, List<A2aPart> parts) {

    public Artifact {
      Objects.requireNonNull(artifactId, "artifactId");
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(parts, "parts");
    }
  }
}
