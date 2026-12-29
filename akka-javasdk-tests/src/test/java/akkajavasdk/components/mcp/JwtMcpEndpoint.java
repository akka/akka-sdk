/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.mcp;

import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.JWT;
import akka.javasdk.annotations.mcp.McpEndpoint;
import akka.javasdk.annotations.mcp.McpTool;
import akka.javasdk.mcp.AbstractMcpEndpoint;

@McpEndpoint(serverName = "jwt", path = "/mcp-jwt")
@Acl(allow = @Acl.Matcher(principal = Acl.Principal.INTERNET))
@JWT(validate = JWT.JwtMethodMode.BEARER_TOKEN, bearerTokenIssuers = "my-issuer-123")
public class JwtMcpEndpoint extends AbstractMcpEndpoint {

  @McpTool(description = "Returns the subject of the token")
  public String subject() {
    return requestContext().getJwtClaims().subject().orElse("none");
  }
}
