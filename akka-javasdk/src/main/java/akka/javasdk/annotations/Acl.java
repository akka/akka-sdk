/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.annotations;

import java.lang.annotation.*;

/**
 * Defines ACL configuration for a resource. Can be defined on endpoint class and methods.
 *
 * <p>On a Consumer annotated with {@link Produce.ServiceStream}, it can only be defined on the
 * class, and applies to the whole stream.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Acl {

  /**
   * Principals that are allowed to access this resource. An incoming request must have at least one
   * principal associated with it in this list to be allowed.
   */
  Matcher[] allow() default {};

  /**
   * After matching an allow rule, an incoming request that has at least one principal that matches
   * a deny rule will be denied.
   */
  Matcher[] deny() default {};

  /**
   * The status code to respond with when access is denied.
   *
   * <p>By default, this will be '403 Forbidden' for HTTP endpoints and 'PERMISSION DENIED (7)' for
   * gRPC endpoints. If set at class-level, it will automatically be inherited by all methods in the
   * class that are not annotated with their own @Acl definition.
   *
   * <p>On a {@link Produce.ServiceStream} Consumer, the value is a gRPC status code.
   *
   * <p>For HTTP, common used values are between 400 and 599, see exhaustive list at
   * https://www.rfc-editor.org/rfc/rfc9110.html#name-status-codes
   *
   * <p>For gRPC, the status codes values can be consulted at
   * https://grpc.github.io/grpc/core/md_doc_statuscodes.html
   */
  int denyCode() default -1;

  /**
   * A principal matcher that can be used in an ACL.
   *
   * <p>A principal is a very broad concept. It can correlate to a person, a system, or a more
   * abstract concept, such as the internet.
   *
   * <p>A single request may have multiple principals associated with it, for example, it may have
   * come from a particular source system, and it may have certain credentials associated with it.
   * When a matcher is applied to the request, the request is considered to match if at least one of
   * the principals attached to the request matches.
   *
   * <p>Each Matcher can be configured with exactly one of 'service', 'spiffe' or 'principal'.
   */
  @Target({ElementType.TYPE, ElementType.METHOD})
  @Retention(RetentionPolicy.RUNTIME)
  @Documented
  @interface Matcher {

    /**
     * Match a service principal.
     *
     * <p>This matches a service in the same project, unless you set {@link #project()}. For a
     * service that is part of a platform service, it matches a service in the same platform
     * service. Use {@link #scope()} to match a service in the project that the platform service is
     * enabled in.
     *
     * <p>Supports glob matching, that is, * means all services in this project, or in the projects
     * that {@link #project()} matches.
     *
     * <p>You can use environment variables, such as {@code ${PAYMENT_SERVICE}}. The service fails
     * at start if a variable is missing, or if the resulting name is empty or has leading or
     * trailing whitespace, or contains a placeholder.
     */
    String service() default "";

    /**
     * The ID of the project of the service matched by {@link #service()}. Only used together with
     * {@link #service()}.
     *
     * <p>If not set, the matcher matches only services in the same project. If set, it matches
     * services in the matching projects in the same region, which can include the same project.
     *
     * <p>Supports glob matching, that is, * means all projects. For example, {@code service = "*",
     * project = "*"} matches all services in all projects.
     *
     * <p>The network policies of both projects must also allow the request.
     *
     * <p>You cannot use it together with {@link Scope#PARENT_PROJECT}. In a platform service, it
     * does not match services in the project that the platform service is enabled in, use {@link
     * Scope#PARENT_PROJECT} for those.
     *
     * <p>In dev mode and in the test kit, the local project has the ID {@code local}.
     *
     * <p>You can use environment variables, such as {@code ${PAYMENT_PROJECT_ID}}. The service
     * fails at start if a variable is missing, or if the resulting ID is empty or has leading or
     * trailing whitespace, or contains a placeholder.
     */
    String project() default "";

    /**
     * Match a calling component by its SPIFFE identity, allowing component-level rules such as all
     * components of a service, all components of a given type, or one specific component.
     *
     * <p>Supports segment-aware glob matching over the {@code /}-separated path: {@code *} matches
     * within a single path segment, and {@code **} (only allowed as the final token) matches across
     * segments. The pattern is matched against the component-path suffix of the caller's SPIFFE id,
     * i.e. {@code svc/<service>/<component-type>/<component-id>}. For example {@code
     * svc/shopping-cart/workflow/checkout} for a single component, {@code svc/shopping-cart/**} for
     * all components of a service, or {@code svc/*}{@code /agent/*} for all agents of any service.
     * Only components that make outbound calls (such as workflows and agents) appear as callers.
     *
     * <p>Only requests from in-mesh peers carry a SPIFFE identity (internet/ingress callers never
     * match). The {@code svc/<service>} part is authenticated; the {@code
     * <component-type>/<component-id>} part is self-asserted by the calling service.
     *
     * <p>You can use environment variables, such as {@code svc/${CHECKOUT_SERVICE}/**}. The service
     * fails at start if a variable is missing, or if the resulting pattern is empty, has leading or
     * trailing whitespace, contains a placeholder, or is not valid.
     */
    String spiffe() default "";

    /**
     * Where the service matched by {@link #service()} is deployed. Only used together with {@link
     * #service()}.
     */
    Scope scope() default Scope.LOCAL;

    /** A principal matcher that can be specified with no additional configuration. */
    Principal principal() default Principal.UNSPECIFIED;
  }

  /** Where a service matched by {@link Matcher#service()} is deployed. */
  enum Scope {
    /**
     * A service in the same project. For a service deployed as part of a platform service, a
     * service in the same platform service.
     */
    LOCAL,
    /**
     * A service in the project that the platform service is enabled in. Only valid for a service
     * deployed as part of a platform service. A deployed user service fails at start with such a
     * rule.
     *
     * <p>The rule never matches in dev mode, in the test kit or in a standalone deployment, where
     * ACL checks are on by default. To call such a method there, disable ACL checks with {@code
     * akka.javasdk.dev-mode.acl.enabled = false} or {@code TestKit.Settings.withAclDisabled()}, or
     * add a {@link #LOCAL} rule with the same service name. A {@link #LOCAL} rule also admits a
     * service with that name in the same platform service when deployed.
     */
    PARENT_PROJECT
  }

  /**
   * This enum contains principal matchers that don't have any configuration, such as a name,
   * associated with them, for ease of reference in annotations.
   */
  enum Principal {
    UNSPECIFIED,
    /**
     * All (or no) principals. This matches all requests regardless of what principals are
     * associated with it.
     */
    ALL,
    /**
     * The internet. This will match all requests that originated from the internet, and passed
     * through the ingress via a configured route.
     */
    INTERNET
  }
}
