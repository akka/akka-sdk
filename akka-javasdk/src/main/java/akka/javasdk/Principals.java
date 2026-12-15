/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk;

import akka.annotation.DoNotInherit;
import java.util.Collection;
import java.util.Optional;

/**
 * The principals associated with a request.
 *
 * <p>Not for user extension, implementation provided by the SDK.
 */
@DoNotInherit
public interface Principals {
  /** Whether this request was from the internet. */
  boolean isInternet();

  /** Whether this is a self request. */
  boolean isSelf();

  /** Whether this request is a backoffice request. */
  boolean isBackoffice();

  /**
   * Whether this request was from a service in the local project.
   *
   * @param name The name of the service.
   */
  boolean isLocalService(String name);

  /** Whether this request was from any service in the local project. */
  boolean isAnyLocalService();

  /**
   * Get the name of the service in the local project that invoked this call, if any. Empty for a
   * service in another project, use {@link #getService()} to include those.
   */
  Optional<String> getLocalService();

  /**
   * Whether this request was from the given service.
   *
   * <p>In a platform service, this does not include services in the project that the platform
   * service is enabled in.
   *
   * @param name The name of the service.
   * @param project The ID of the project of the service. It can be the local project.
   */
  boolean isService(String name, String project);

  /**
   * Whether this request was from any service in any project in the same region. False for a self
   * request, see {@link #isSelf()}.
   *
   * <p>In a platform service, this does not include services in the project that the platform
   * service is enabled in.
   */
  boolean isAnyService();

  /**
   * Get the service that invoked this call, if any. It can be in the local project or in another
   * project. Empty for a self request.
   *
   * <p>In a platform service, this does not include services in the project that the platform
   * service is enabled in.
   */
  Optional<Principal.Service> getService();

  /** Get the principals associated with this request. */
  Collection<Principal> get();
}
