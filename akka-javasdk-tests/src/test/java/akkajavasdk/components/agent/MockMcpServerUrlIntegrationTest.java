/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import static akka.javasdk.testkit.TestModelProvider.AutonomousAgentTools.completeTask;
import static org.assertj.core.api.Assertions.assertThat;

import akka.javasdk.testkit.MockMcpServer;
import akka.javasdk.testkit.TestKit;
import akka.javasdk.testkit.TestKitSupport;
import akka.javasdk.testkit.TestModelProvider;
import akka.javasdk.testkit.TestModelProvider.AiResponse;
import akka.javasdk.testkit.TestModelProvider.ToolInvocationRequest;
import akkajavasdk.Junit5LogCapturing;
import akkajavasdk.components.agent.autonomous.McpServiceAutonomousTestAgent;
import akkajavasdk.components.agent.autonomous.TestTasks;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(Junit5LogCapturing.class)
public class MockMcpServerUrlIntegrationTest extends TestKitSupport {

  private static final List<String> calledTools = new CopyOnWriteArrayList<>();

  private final TestModelProvider model = new TestModelProvider();
  private final TestModelProvider autonomousModel = new TestModelProvider();

  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT
        .withModelProvider(RemoteMcpUrlTestAgent.class, model)
        .withModelProvider(McpServiceAutonomousTestAgent.class, autonomousModel)
        .withMockedMcpServer(
            MockMcpServer.forService("weather-service")
                .withTool("forecast", "Forecast", arguments -> record("forecast", "sunny")))
        .withMockedMcpServer(
            MockMcpServer.forServer("https://Alerts.example.com/SSE")
                .withTool("alerts", "Alerts", arguments -> record("alerts", "none")));
  }

  private static String record(String tool, String result) {
    calledTools.add(tool);
    return result;
  }

  @AfterEach
  public void afterEach() {
    model.reset();
    autonomousModel.reset();
    calledTools.clear();
  }

  @Test
  public void shouldCallAMockedToolOfAServiceAndOfAServer() {
    model
        .whenMessage(message -> message.contains("weather"))
        .reply(new ToolInvocationRequest("forecast", "{}"));
    model
        .whenToolResult(result -> result.name().equals("forecast"))
        .thenReply(result -> new AiResponse(new ToolInvocationRequest("alerts", "{}")));
    model
        .whenToolResult(result -> result.name().equals("alerts"))
        .thenReply(result -> new AiResponse("alerts: " + result.content()));

    var reply =
        componentClient
            .forAgent()
            .inSession(UUID.randomUUID().toString())
            .method(RemoteMcpUrlTestAgent::query)
            .invoke("what is the weather?");

    assertThat(reply).isEqualTo("alerts: none");
    assertThat(calledTools).containsExactly("forecast", "alerts");
  }

  @Test
  public void shouldCallAMockedToolFromAnAutonomousAgent() {
    autonomousModel
        .whenMessage(message -> message.contains("forecast"))
        .reply(new ToolInvocationRequest("forecast", "{}"));
    autonomousModel
        .whenToolResult(result -> result.name().equals("forecast"))
        .thenReply(result -> new AiResponse(completeTask(result.content())));

    var taskId =
        componentClient
            .forAutonomousAgent(McpServiceAutonomousTestAgent.class, UUID.randomUUID().toString())
            .runSingleTask(TestTasks.STRING_TASK.instructions("get the forecast"));

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.SECONDS)
        .untilAsserted(
            () ->
                assertThat(componentClient.forTask(taskId).get(TestTasks.STRING_TASK).result())
                    .contains("sunny"));
    assertThat(calledTools).containsExactly("forecast");
  }
}
