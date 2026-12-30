/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit;

import akka.annotation.DoNotInherit;
import akka.javasdk.a2a.A2aAgentMessage;
import akka.javasdk.a2a.A2aPart;
import akka.javasdk.a2a.A2aResponse;
import akka.javasdk.a2a.A2aTask;
import akka.javasdk.a2a.A2aTaskUpdate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * A client for one A2A endpoint of the service under test. It sends the requests over HTTP, so the
 * ACL and JWT rules of the endpoint apply. Get it with {@link TestKit#getA2aEndpointClient(Class)}.
 *
 * <p>The methods throw {@link A2aClientException} when the service does not answer with a result,
 * for example for an unknown task or a request that an ACL rejects.
 *
 * <p>The service and the testkit HTTP client limit the time of a call. By default, a call without a
 * stream that takes longer than 20 seconds gets an {@link A2aClientException} with the HTTP status
 * 503. A stream that stays open longer than 30 seconds fails with a {@link
 * java.util.concurrent.TimeoutException}, and the events received so far are lost. The methods do
 * not declare this checked exception, so catch {@code Exception} to handle it. To change the
 * limits, set {@code akka.http.server.request-timeout} as a JVM system property. The test
 * configuration does not change them.
 *
 * <p>Not for user extension, instances provided by the testkit.
 */
@DoNotInherit
public interface A2aEndpointClient {

  /**
   * @return A client that also sends this header, for example {@code Authorization} with a JWT. It
   *     replaces an earlier header of the same name.
   */
  A2aEndpointClient withHeader(String name, String value);

  /** The Agent Card of the endpoint. */
  AgentCard agentCard();

  /** Send a message with one text part. */
  Reply sendMessage(String text);

  Reply sendMessage(Message message);

  /** Like {@link #sendStreamingMessage(Message)}, with one text part. */
  Reply sendStreamingMessage(String text);

  /**
   * Send a message and follow the answer. Returns when the stream closes: at once for an answer
   * that is a message, or a task that is finished or waits for the caller. For another task, it
   * returns after an update that finishes the task or makes it wait, or when the source of the
   * updates completes.
   */
  Reply sendStreamingMessage(Message message);

  A2aTask getTask(String taskId);

  /** Cancel a task and return the task after the cancel. */
  A2aTask cancelTask(String taskId);

  /**
   * Follow the updates of a task. Returns when the stream closes: after an update with a terminal
   * state, {@code INPUT_REQUIRED} or {@code AUTH_REQUIRED}, or when the source of the updates
   * completes. A subscription to a task that already waits for the caller also stays open until one
   * of these happens. The endpoint rejects a task in a terminal state, read it with {@link
   * #getTask}.
   */
  Reply subscribeToTask(String taskId);

  /**
   * A message to send to the endpoint. The client generates the message id.
   *
   * @param contextId The context id of the conversation, empty for the first message.
   * @param taskId The id of the task that the message continues.
   * @param metadata Plain JSON values: strings, numbers, booleans, null, and maps and lists of
   *     those.
   */
  record Message(
      List<A2aPart> parts,
      Optional<String> contextId,
      Optional<String> taskId,
      Map<String, Object> metadata) {

    public Message {
      Objects.requireNonNull(parts, "parts");
      Objects.requireNonNull(contextId, "contextId");
      Objects.requireNonNull(taskId, "taskId");
      Objects.requireNonNull(metadata, "metadata");
    }

    /** A message with one text part. */
    public static Message text(String text) {
      return of(A2aPart.text(text));
    }

    /** A message with the given parts. */
    public static Message of(A2aPart... parts) {
      return new Message(List.of(parts), Optional.empty(), Optional.empty(), Map.of());
    }

    public Message withContextId(String contextId) {
      return new Message(parts, Optional.of(contextId), taskId, metadata);
    }

    public Message withTaskId(String taskId) {
      return new Message(parts, contextId, Optional.of(taskId), metadata);
    }

    public Message withMetadata(Map<String, Object> metadata) {
      return new Message(parts, contextId, taskId, metadata);
    }
  }

  /**
   * The answer of the endpoint.
   *
   * @param contextId The context id of the conversation. Send it with the next message.
   * @param response A message or a task. For a stream, this is the first event, so a task has the
   *     status from before the updates. The last status update, if any, has the latest status.
   * @param updates The updates of the task that followed it in a stream, in order. Empty for a call
   *     that does not stream.
   */
  record Reply(String contextId, A2aResponse response, List<A2aTaskUpdate> updates) {

    /** The message of the agent. Fails when the answer is a task. */
    public A2aAgentMessage message() {
      if (response instanceof A2aAgentMessage message) return message;
      throw new IllegalStateException("The endpoint answered with a task: " + response);
    }

    /** The task. Fails when the answer is a message. */
    public A2aTask task() {
      if (response instanceof A2aTask task) return task;
      throw new IllegalStateException("The endpoint answered with a message: " + response);
    }

    /** The text parts of {@link #message()}, joined with new lines. */
    public String text() {
      return message().parts().stream()
          .map(A2aPart::content)
          .filter(content -> content instanceof A2aPart.Content.Text)
          .map(content -> ((A2aPart.Content.Text) content).text())
          .collect(Collectors.joining("\n"));
    }
  }

  /**
   * @param url The URL of the JSON-RPC interface.
   * @param streaming True when the endpoint streams the updates of tasks.
   */
  record AgentCard(
      String name,
      String description,
      String version,
      Optional<Provider> provider,
      String url,
      boolean streaming,
      List<Skill> skills) {}

  record Provider(String organization, String url) {}

  record Skill(
      String id, String name, String description, List<String> tags, List<String> examples) {}
}
