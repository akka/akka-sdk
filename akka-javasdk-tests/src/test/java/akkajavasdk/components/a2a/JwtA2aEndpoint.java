/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.a2a;

import akka.javasdk.a2a.A2aAgentMessage;
import akka.javasdk.a2a.A2aUserMessage;
import akka.javasdk.a2a.AbstractA2aEndpoint;
import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.JWT;
import akka.javasdk.annotations.a2a.A2aEndpoint;

@A2aEndpoint(
    path = "/a2a/jwt",
    name = "JWT agent",
    description = "An agent that needs a bearer token",
    version = "1.0.0")
@Acl(allow = @Acl.Matcher(principal = Acl.Principal.ALL))
@JWT(validate = JWT.JwtMethodMode.BEARER_TOKEN, bearerTokenIssuers = "my-issuer-123")
public class JwtA2aEndpoint extends AbstractA2aEndpoint {

  @Override
  public A2aAgentMessage onMessage(A2aUserMessage message) {
    return A2aAgentMessage.text(
        "caller="
            + requestContext().callerId().orElse("none")
            + "|session="
            + requestContext().sessionId());
  }
}
