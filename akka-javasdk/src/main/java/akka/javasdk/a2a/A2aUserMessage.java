/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.a2a;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * A message from the A2A caller.
 *
 * @param messageId set by the caller
 * @param contextId the context id of the conversation. The caller sets it to group the messages of
 *     a conversation. For a message with a task id, this is the context id of the task. The runtime
 *     generates one for the first message, and sends it to the caller with an {@link
 *     A2aAgentMessage}. With an {@link A2aTask}, the runtime sends {@link A2aTask#contextId()}.
 * @param taskId the id of the task that the message continues, empty for a message that does not
 *     continue a task
 * @param metadata plain JSON values: strings, numbers, booleans, null, and maps and lists of those
 * @param referenceTaskIds the ids of other tasks that the message refers to, empty when the caller
 *     sends none. The runtime does not check that the tasks exist or that the caller may see them.
 * @param extensions the URIs of the protocol extensions that the message uses, empty when the
 *     caller sends none
 */
public record A2aUserMessage(
    String messageId,
    String contextId,
    Optional<String> taskId,
    List<A2aPart> parts,
    Map<String, Object> metadata,
    List<String> referenceTaskIds,
    List<String> extensions) {

  public A2aUserMessage {
    Objects.requireNonNull(messageId, "messageId");
    Objects.requireNonNull(contextId, "contextId");
    Objects.requireNonNull(taskId, "taskId");
    Objects.requireNonNull(parts, "parts");
    Objects.requireNonNull(metadata, "metadata");
    Objects.requireNonNull(referenceTaskIds, "referenceTaskIds");
    Objects.requireNonNull(extensions, "extensions");
  }

  /**
   * @return The text of all text parts, joined with new lines. Empty if the message has no text
   *     part.
   */
  public String text() {
    return parts.stream()
        .map(A2aPart::content)
        .filter(content -> content instanceof A2aPart.Content.Text)
        .map(content -> ((A2aPart.Content.Text) content).text())
        .collect(Collectors.joining("\n"));
  }
}
