package com.example.application;

import akka.javasdk.agent.Agent;
import akka.javasdk.agent.RemoteMcpTools;
import akka.javasdk.annotations.Component;

@Component(id = "remote-mcp-named-server-agent")
public class RemoteMcpNamedServerAgent extends Agent {

  record AgentResponse(String answer) {}

  private static final String SYSTEM_MESSAGE =
    """
    You are a helpful assistant.
    Use the search tool to find an answer.
    """.stripIndent();

  // tag::mcp-named-server[]
  public Effect<AgentResponse> query(String message) {
    return effects()
      .systemMessage(SYSTEM_MESSAGE)
      .mcpTools(
        RemoteMcpTools.named("tools") // <1>
          .withAllowedToolNames("search")
      )
      .userMessage(message)
      .responseAs(AgentResponse.class)
      .thenReply();
  }
  // end::mcp-named-server[]

}
