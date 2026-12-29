/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.a2a;

import akka.NotUsed;
import akka.annotation.InternalApi;
import akka.stream.javadsl.Source;
import java.util.Optional;

/**
 * Base class for A2A (Agent2Agent protocol) endpoints, annotated with {@link
 * akka.javasdk.annotations.a2a.A2aEndpoint}.
 *
 * <p>The endpoint receives all messages for the agent. A2A has no skill selector, so the endpoint
 * decides which component handles a message.
 *
 * <pre>{@code
 * @Acl(allow = @Acl.Matcher(principal = Acl.Principal.ALL))
 * @JWT(validate = JWT.JwtMethodMode.BEARER_TOKEN, bearerTokenIssuers = "my-issuer")
 * @A2aEndpoint(name = "Claims", description = "Answers questions about claims", version = "1.0.0")
 * public class ClaimsA2aEndpoint extends AbstractA2aEndpoint {
 *   private final ComponentClient componentClient;
 *
 *   public ClaimsA2aEndpoint(ComponentClient componentClient) {
 *     this.componentClient = componentClient;
 *   }
 *
 *   @Override
 *   public A2aAgentMessage onMessage(A2aUserMessage message) {
 *     var answer = componentClient
 *         .forAgent()
 *         .inSession(requestContext().sessionId())
 *         .method(ClaimStatusAgent::ask)
 *         .invoke(message.text());
 *     return A2aAgentMessage.text(answer);
 *   }
 * }
 * }</pre>
 */
public abstract class AbstractA2aEndpoint {
  private volatile A2aRequestContext context;

  /**
   * INTERNAL API
   *
   * @hidden
   */
  @InternalApi
  public final void _internalSetRequestContext(A2aRequestContext context) {
    this.context = context;
  }

  /**
   * Always available from {@link #onMessage}, {@link #getTask}, {@link #taskUpdates} and {@link
   * #cancelTask}, not available from the constructor.
   */
  protected final A2aRequestContext requestContext() {
    if (context == null) {
      throw new IllegalStateException(
          "The request context can only be accessed from the request handling methods of the"
              + " endpoint.");
    }
    return context;
  }

  /**
   * Handle a message from a caller.
   *
   * <p>Throwing an exception gives the caller an internal error without details.
   */
  public abstract A2aResponse onMessage(A2aUserMessage message);

  /**
   * Read a task by its id. The returned task must have the given id. Empty when there is no task
   * with the id, or when the task belongs to another caller. Empty by default.
   *
   * <p>The runtime also calls this method before {@link #onMessage}, for a message with a task id.
   * An empty result rejects the message.
   *
   * <p>Any caller that the ACL allows can ask for any task id. Compare {@code
   * requestContext().callerId()} with the owner of the task, and return empty for another caller.
   * An empty {@code callerId()} must never match an owner. This check also covers {@link
   * #taskUpdates}, {@link #cancelTask} and messages with a task id.
   *
   * <p>Throwing an exception gives the caller an internal error without details.
   */
  public Optional<A2aTask> getTask(String taskId) {
    return Optional.empty();
  }

  /**
   * The updates of a task, for a caller that follows the task. Override this method and {@link
   * #getTask} to support streaming. The Agent Card then lists the streaming capability.
   *
   * <p>The caller first receives the task from {@link #getTask}, then the updates. The first
   * updates can be older than the task or repeat its changes.
   *
   * <ul>
   *   <li>Send an update only after {@link #getTask} can return it.
   *   <li>End the updates with a terminal status. An update with the state {@code INPUT_REQUIRED}
   *       or {@code AUTH_REQUIRED} also closes the stream. Without such a status, the stream stays
   *       open until the source completes.
   *   <li>Return an ended task from {@link #getTask} for some time. A caller that subscribes late
   *       can then read the result.
   *   <li>Send a complete artifact when a repeated or missing chunk matters. A caller that
   *       subscribes between two chunks can receive a chunk twice or miss it.
   * </ul>
   *
   * <p>The SDK calls this method only after {@link #getTask} returned the task to the same caller.
   *
   * <p>Throwing an exception ends the stream with an internal error without details.
   */
  public Source<A2aTaskUpdate, NotUsed> taskUpdates(String taskId) {
    throw new UnsupportedOperationException("The endpoint does not stream the updates of a task.");
  }

  /**
   * Cancel a task and return the task after the cancel. The returned task must have the given id.
   * Empty when the task cannot be canceled. Override this method and {@link #getTask} to support
   * canceling.
   *
   * <p>The SDK calls this method only after {@link #getTask} returned the task to the same caller,
   * and only for a task that is not in a terminal state. The task can end after that read. Return
   * empty in that case.
   *
   * <p>Throwing an exception gives the caller an internal error without details.
   */
  public Optional<A2aTask> cancelTask(String taskId) {
    throw new UnsupportedOperationException("The endpoint does not cancel tasks.");
  }
}
