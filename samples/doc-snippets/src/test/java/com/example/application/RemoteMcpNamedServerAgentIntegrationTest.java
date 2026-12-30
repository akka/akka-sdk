package com.example.application;

import static org.junit.jupiter.api.Assertions.assertEquals;

import akka.javasdk.testkit.MockMcpServer;
import akka.javasdk.testkit.TestKit;
import akka.javasdk.testkit.TestKitSupport;
import akka.javasdk.testkit.TestModelProvider;
import akka.javasdk.testkit.TestModelProvider.AiResponse;
import akka.javasdk.testkit.TestModelProvider.ToolInvocationRequest;
import java.util.UUID;
import org.junit.jupiter.api.Test;

public class RemoteMcpNamedServerAgentIntegrationTest extends TestKitSupport {

  private final TestModelProvider model = new TestModelProvider();

  // tag::mock-mcp-server[]
  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT.withModelProvider(
      RemoteMcpNamedServerAgent.class,
      model
    ).withMockedMcpServer( // <1>
      MockMcpServer.named("tools").withTool( // <2>
        "search", // <3>
        "Searches the knowledge base",
        """
        {"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}
        """, // <4>
        arguments -> "Claim 42 is open" // <5>
      )
    );
  }

  // end::mock-mcp-server[]

  @Test
  public void shouldAnswerWithTheResultOfTheTool() {
    model
      .whenMessage(message -> message.equals("What is the status of claim 42?"))
      .reply(new ToolInvocationRequest("search", "{\"query\":\"claim 42\"}"));
    model
      .whenToolResult(result -> true)
      .thenReply(result -> new AiResponse("{\"answer\":\"" + result.content() + "\"}"));

    var response = componentClient
      .forAgent()
      .inSession(UUID.randomUUID().toString())
      .method(RemoteMcpNamedServerAgent::query)
      .invoke("What is the status of claim 42?");

    assertEquals("Claim 42 is open", response.answer());
  }
}
