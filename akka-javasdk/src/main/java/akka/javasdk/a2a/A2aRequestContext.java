/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.a2a;

import akka.annotation.DoNotInherit;
import akka.http.javadsl.model.HttpHeader;
import akka.javasdk.JwtClaims;
import akka.javasdk.Principals;
import akka.javasdk.SpiffeContext;
import akka.javasdk.Tracing;
import java.util.List;
import java.util.Optional;

/**
 * Context information available while an A2A endpoint handles a message, reads a task, streams the
 * updates of a task or cancels a task.
 *
 * <p>Not for user extension, implementation provided by the SDK.
 */
@DoNotInherit
public interface A2aRequestContext {

  /**
   * @return The principals associated with this request.
   */
  Principals getPrincipals();

  /**
   * @return The JWT claims associated with this request. Fails if the endpoint has no {@link
   *     akka.javasdk.annotations.JWT} annotation.
   */
  JwtClaims getJwtClaims();

  /** Access to tracing for custom app specific tracing. */
  Tracing tracing();

  /**
   * @return A header with the given name (case ignored) if present in the current request.
   */
  Optional<HttpHeader> requestHeader(String headerName);

  /**
   * @return A list with all the headers of the current request
   */
  List<HttpHeader> allRequestHeaders();

  /**
   * The SPIFFE context for this endpoint, including the caller's identity if the request came from
   * another Akka service in the same project. Empty when SPIFFE is disabled.
   */
  Optional<SpiffeContext> getSpiffeContext();

  /**
   * The identity of the caller. The value is one of these, or empty for an anonymous caller:
   *
   * <ul>
   *   <li>{@code jwt:<iss>:<sub>} when the request has a JWT with a {@code sub} claim. {@code iss}
   *       is the {@code iss} claim, empty if the token has none. Both parts have {@code %}, {@code
   *       :} and the NUL character percent-encoded, so {@code :} only separates the parts.
   *   <li>{@code service:<name>} for a call from another service, with the name percent-encoded in
   *       the same way.
   *   <li>{@code self} for a call from the service itself.
   * </ul>
   *
   * A JWT takes precedence over the calling service.
   */
  Optional<String> callerId();

  /**
   * The context id of the conversation. This is the context id of the message. For a message with a
   * task id, this is the context id of the task. The runtime generates one for the first message of
   * a conversation, and sends it to the caller with an {@link A2aAgentMessage}. With an {@link
   * A2aTask}, the runtime sends {@link A2aTask#contextId()}.
   *
   * @throws IllegalStateException in {@link AbstractA2aEndpoint#getTask}, {@link
   *     AbstractA2aEndpoint#taskUpdates} and {@link AbstractA2aEndpoint#cancelTask}
   */
  String contextId();

  /**
   * An id for a session of an agent, to keep the history of the conversation. The id is scoped by
   * the caller and the context id, so a caller cannot reach the session of another caller by
   * sending the same context id. An anonymous caller has no identity to scope by, so each request
   * of an anonymous caller gets a new session id.
   *
   * @throws IllegalStateException in {@link AbstractA2aEndpoint#getTask}, {@link
   *     AbstractA2aEndpoint#taskUpdates} and {@link AbstractA2aEndpoint#cancelTask}
   */
  String sessionId();
}
