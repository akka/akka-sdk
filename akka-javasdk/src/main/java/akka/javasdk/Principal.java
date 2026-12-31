/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk;

import java.util.Objects;

/** A principal associated with a request. */
public interface Principal {

  /** Basic principals that have no additional configuration. */
  enum Basic implements Principal {
    INTERNET,
    SELF,
    BACKOFFICE
  }

  /**
   * A service principal. It is a service in the local project, or a service in another project in
   * the same region.
   */
  class Service implements Principal {
    private final String name;
    private final String project;
    private final boolean local;

    private Service(String name, String project, boolean local) {
      this.name = Objects.requireNonNull(name);
      this.project = Objects.requireNonNull(project);
      this.local = local;
      if (!local && project.isEmpty()) {
        throw new IllegalArgumentException("A service that is not local requires a project");
      }
    }

    /** The name of the service. */
    public String getName() {
      return name;
    }

    /**
     * The ID of the project of the service. A request from a service always has a project. It is
     * the empty string only for a principal that you create with {@link
     * Principal#localService(String)}.
     */
    public String getProject() {
      return project;
    }

    /** Whether the service is in the local project. */
    public boolean isLocal() {
      return local;
    }

    /**
     * Local services are equal if they have the same name. Other services also need the project.
     */
    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (!(o instanceof Service that)) return false;
      return local == that.local
          && Objects.equals(name, that.name)
          && (local || Objects.equals(project, that.project));
    }

    @Override
    public int hashCode() {
      return Objects.hash(name, local, local ? null : project);
    }

    @Override
    public String toString() {
      return "Service(" + project + "/" + name + ")";
    }
  }

  /**
   * A local service principal.
   *
   * @deprecated Use {@link Service} and check {@link Service#isLocal()}.
   */
  @Deprecated
  final class LocalService extends Service {

    private LocalService(String name, String project) {
      super(name, project, true);
    }

    @Override
    public String toString() {
      return "LocalService(" + getName() + ")";
    }
  }

  /** Abstract principal representing all requests from the internet */
  Principal INTERNET = Basic.INTERNET;

  /** Abstract principal representing all requests from self */
  Principal SELF = Basic.SELF;

  /** Abstract principal representing all requests from the backoffice */
  Principal BACKOFFICE = Basic.BACKOFFICE;

  /**
   * Create a local service principal with the given name and an empty project. Use it to create
   * principals in tests.
   */
  static LocalService localService(String name) {
    return new LocalService(name, "");
  }

  /**
   * Create a local service principal with the given name, in the local project with the given ID
   */
  static LocalService localService(String name, String project) {
    return new LocalService(name, project);
  }

  /** Create a principal for a service in another project */
  static Service service(String name, String project) {
    return new Service(name, project, false);
  }
}
