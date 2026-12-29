/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.annotations.a2a;

import java.lang.annotation.*;

/**
 * Annotation to mark a class as an A2A (Agent2Agent protocol) agent that other agents can call.
 *
 * <p>The annotated class must extend {@link akka.javasdk.a2a.AbstractA2aEndpoint}. The class is the
 * A2A agent. It translates between A2A messages and the components of the service. Components are
 * not exposed to A2A callers directly.
 *
 * <p>The runtime serves the Agent Card at {@code <path>/.well-known/agent-card.json}, and the A2A
 * JSON-RPC interface at {@code path}. The endpoint at the root path also serves the card at {@code
 * /.well-known/agent-card.json}. A service can have several A2A endpoints, each with its own path.
 * Only one can be at the root. The build fails when two A2A endpoints use the same path. The
 * runtime fails to start the service when another endpoint uses the same path and HTTP method: the
 * JSON-RPC interface uses POST and the card uses GET.
 *
 * <p>Access is controlled with {@link akka.javasdk.annotations.Acl} and {@link
 * akka.javasdk.annotations.JWT} on the class. They apply to the card and to all calls. They are not
 * supported on methods. The card of an endpoint with a {@code @JWT} that validates the bearer token
 * declares that a caller sends a JWT as a bearer token.
 *
 * <p><strong>Constructor Injection:</strong> Annotated classes can accept the same types as an
 * {@link akka.javasdk.annotations.mcp.McpEndpoint}, except {@link
 * akka.javasdk.mcp.McpRequestContext}, and also {@link akka.javasdk.a2a.A2aRequestContext}.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface A2aEndpoint {
  /**
   * @return The path to publish the endpoint at, defaults to the root path
   */
  String path() default "/";

  /**
   * @return Name of the agent in the Agent Card
   */
  String name();

  /**
   * @return Description of the agent in the Agent Card
   */
  String description();

  /**
   * @return Version of the agent in the Agent Card
   */
  String version();

  /**
   * @return Name of the organization that provides the agent, empty for none. Set together with
   *     {@link #providerUrl()}.
   */
  String providerOrganization() default "";

  /**
   * @return Web site of the organization that provides the agent, empty for none. Set together with
   *     {@link #providerOrganization()}.
   */
  String providerUrl() default "";

  /**
   * @return The skills to list in the Agent Card
   */
  A2aSkill[] skills() default {};
}
