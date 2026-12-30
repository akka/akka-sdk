/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import static org.assertj.core.api.Assertions.assertThat;

import akka.javasdk.testkit.MockMcpServer;
import akka.javasdk.testkit.TestKit;
import akka.javasdk.testkit.TestKitSupport;
import akka.javasdk.testkit.TestModelProvider;
import akka.javasdk.testkit.TestModelProvider.ToolInvocationRequest;
import akkajavasdk.Junit5LogCapturing;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(Junit5LogCapturing.class)
public class MockMcpServerIntegrationTest extends TestKitSupport {

  private static final List<String> receivedArguments = new CopyOnWriteArrayList<>();

  record Location(String city, int sensors) {}

  private final TestModelProvider model = new TestModelProvider();

  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT
        .withModelProvider(RemoteMcpNamedTestAgent.class, model)
        .withMockedMcpServer(
            MockMcpServer.named("weather")
                .withTool(
                    "forecast",
                    "Forecast for a city",
                    """
                    {"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}
                    """,
                    arguments -> {
                      receivedArguments.add(arguments);
                      return "sunny";
                    })
                .withTool("location", "Where the station is", arguments -> new Location("Lund", 3))
                .withTool(
                    "station-status",
                    "Status of the weather station",
                    arguments -> {
                      throw new IllegalStateException("station is offline");
                    }));
  }

  @AfterEach
  public void afterEach() {
    model.reset();
    receivedArguments.clear();
  }

  @Test
  public void shouldCallAMockedTool() {
    model
        .whenMessage(message -> message.contains("weather"))
        .reply(new ToolInvocationRequest("forecast", "{\"city\":\"Lund\"}"));
    model
        .whenToolResult(result -> result.name().equals("forecast"))
        .thenReply(result -> new TestModelProvider.AiResponse("it is " + result.content()));

    assertThat(ask("what is the weather?")).isEqualTo("it is sunny");
    assertThat(receivedArguments).containsExactly("{\"city\":\"Lund\"}");
  }

  @Test
  public void shouldSerializeAReturnedObjectToJson() {
    model
        .whenMessage(message -> message.contains("where"))
        .reply(new ToolInvocationRequest("location", "{}"));
    model
        .whenToolResult(result -> result.name().equals("location"))
        .thenReply(result -> new TestModelProvider.AiResponse(result.content()));

    assertThat(ask("where is it?")).isEqualTo("{\"city\":\"Lund\",\"sensors\":3}");
  }

  @Test
  public void shouldReturnAnErrorResultWhenTheHandlerThrows() {
    model
        .whenMessage(message -> message.contains("station"))
        .reply(new ToolInvocationRequest("station-status", "{}"));
    model
        .whenToolResult(result -> result.name().equals("station-status"))
        .thenReply(
            result -> new TestModelProvider.AiResponse(result.isError() + ": " + result.content()));

    assertThat(ask("is the station up?")).isEqualTo("true: station is offline");
  }

  private String ask(String question) {
    return componentClient
        .forAgent()
        .inSession(UUID.randomUUID().toString())
        .method(RemoteMcpNamedTestAgent::query)
        .invoke(question);
  }
}
