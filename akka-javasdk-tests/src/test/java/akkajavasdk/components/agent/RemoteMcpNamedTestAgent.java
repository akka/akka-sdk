/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import akka.javasdk.agent.Agent;
import akka.javasdk.agent.RemoteMcpTools;
import akka.javasdk.annotations.Component;

/** Uses the tools of a remote MCP server of the configuration. */
@Component(id = "remote-mcp-named-test-agent")
public class RemoteMcpNamedTestAgent extends Agent {

  public Effect<String> query(String question) {
    return effects()
        .systemMessage("You are a helpful...")
        .mcpTools(RemoteMcpTools.named("weather"))
        .userMessage(question)
        .thenReply();
  }
}
