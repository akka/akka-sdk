/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.a2a;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The state of a task of an A2A endpoint. The caller reads the current state with the task id, or
 * follows the updates of the task.
 *
 * @param taskId the id of the task, not blank
 * @param contextId the context id of the message that started the task, not empty. Another value
 *     gives the caller a different conversation.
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
    requireNotBlank(taskId, "taskId");
    Objects.requireNonNull(contextId, "contextId");
    if (contextId.isEmpty()) throw new IllegalArgumentException("[contextId] must not be empty");
    Objects.requireNonNull(status, "status");
    Objects.requireNonNull(artifacts, "artifacts");
    Objects.requireNonNull(metadata, "metadata");
  }

  /** A task without artifacts and metadata. */
  public static A2aTask of(String taskId, String contextId, Status status) {
    return new A2aTask(taskId, contextId, status, List.of(), Map.of());
  }

  /** A copy of this task with the given artifacts. */
  public A2aTask withArtifacts(List<Artifact> artifacts) {
    return new A2aTask(taskId, contextId, status, artifacts, metadata);
  }

  /** A copy of this task with the given metadata. */
  public A2aTask withMetadata(Map<String, Object> metadata) {
    return new A2aTask(taskId, contextId, status, artifacts, metadata);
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
   * @param timestamp the time the task got this status
   */
  public record Status(State state, List<A2aPart> message, Instant timestamp) {

    public Status {
      Objects.requireNonNull(state, "state");
      Objects.requireNonNull(message, "message");
      Objects.requireNonNull(timestamp, "timestamp");
    }
  }

  /**
   * An output of a task.
   *
   * @param artifactId the id of the artifact, not blank
   * @param parts at least one part
   */
  public record Artifact(String artifactId, Optional<String> name, List<A2aPart> parts) {

    public Artifact {
      requireNotBlank(artifactId, "artifactId");
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(parts, "parts");
      if (parts.isEmpty()) throw new IllegalArgumentException("[parts] must not be empty");
    }
  }

  private static void requireNotBlank(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) throw new IllegalArgumentException("[" + name + "] must not be blank");
  }
}
