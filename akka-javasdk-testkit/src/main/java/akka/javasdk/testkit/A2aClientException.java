/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit;

import java.util.OptionalInt;

/**
 * A request of an {@link A2aEndpointClient} that the service did not answer with a result. A task
 * that fails is not such a case, it has the state {@code FAILED}.
 */
public final class A2aClientException extends RuntimeException {

  private final int httpStatus;
  private final Integer errorCode;

  public A2aClientException(String message, int httpStatus, OptionalInt errorCode) {
    super(message);
    this.httpStatus = httpStatus;
    this.errorCode = errorCode.isPresent() ? errorCode.getAsInt() : null;
  }

  /** The HTTP status of the response, such as 403 when an ACL rejects the request. */
  public int httpStatus() {
    return httpStatus;
  }

  /** The JSON-RPC error code, empty when the response has no JSON-RPC error. */
  public OptionalInt errorCode() {
    return errorCode == null ? OptionalInt.empty() : OptionalInt.of(errorCode);
  }
}
