/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import akka.javasdk.agent.Agent;
import akka.javasdk.agent.RemoteMcpTools;
import akka.javasdk.annotations.Component;

/** Uses the tools of another service and of a server at a URL. */
@Component(id = "remote-mcp-url-test-agent")
public class RemoteMcpUrlTestAgent extends Agent {

  public Effect<String> query(String question) {
    return effects()
        .systemMessage("You are a helpful...")
        .mcpTools(
            RemoteMcpTools.fromService("weather-service"),
            RemoteMcpTools.fromServer("https://alerts.example.com/sse"))
        .userMessage(question)
        .thenReply();
  }
}
