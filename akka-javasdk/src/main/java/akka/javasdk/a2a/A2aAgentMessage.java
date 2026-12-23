/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.a2a;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A message from the agent that answers a message without a task.
 *
 * @param metadata plain JSON values: strings, numbers, booleans, null, and maps and lists of those
 */
public record A2aAgentMessage(List<A2aPart> parts, Map<String, Object> metadata)
    implements A2aResponse {

  public A2aAgentMessage {
    Objects.requireNonNull(parts, "parts");
    Objects.requireNonNull(metadata, "metadata");
  }

  /** A message with one text part. */
  public static A2aAgentMessage text(String text) {
    return of(A2aPart.text(text));
  }

  /**
   * A message with one data part.
   *
   * @param value plain JSON values: strings, numbers, booleans, null, and maps and lists of those
   */
  public static A2aAgentMessage data(Object value) {
    return of(A2aPart.data(value));
  }

  /** A message with the given parts. */
  public static A2aAgentMessage of(A2aPart... parts) {
    return new A2aAgentMessage(List.of(parts), Map.of());
  }

  /** A copy of this message with the given metadata. */
  public A2aAgentMessage withMetadata(Map<String, Object> metadata) {
    return new A2aAgentMessage(parts, metadata);
  }
}
