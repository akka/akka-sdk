/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.mcp;

import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.mcp.*;
import akka.javasdk.mcp.AbstractMcpEndpoint;

@McpEndpoint(
    serverName = "secured",
    serverVersion = "1.2.3",
    instructions = "Only for services",
    path = "/mcp-secured")
@Acl(allow = @Acl.Matcher(service = "allowed-service"))
public class SecuredMcpEndpoint extends AbstractMcpEndpoint {

  @McpTool(
      description = "Returns a request header",
      annotations = {ToolAnnotation.ReadOnly, ToolAnnotation.ClosedWorld})
  public String header() {
    return requestContext().requestHeader("X-Test").map(header -> header.value()).orElse("none");
  }

  @McpResource(uri = "file:///broken", name = "broken")
  public String brokenResource() {
    throw new IllegalStateException("broken resource");
  }

  @McpPrompt(description = "Fails")
  public String brokenPrompt() {
    throw new IllegalStateException("broken prompt");
  }
}
