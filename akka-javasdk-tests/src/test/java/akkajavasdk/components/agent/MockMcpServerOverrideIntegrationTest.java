/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import akka.javasdk.testkit.MockMcpServer;
import akka.javasdk.testkit.TestKit;
import akka.javasdk.testkit.TestKitSupport;
import akka.javasdk.testkit.TestModelProvider;
import akkajavasdk.Junit5LogCapturing;
import com.typesafe.config.ConfigFactory;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(Junit5LogCapturing.class)
public class MockMcpServerOverrideIntegrationTest extends TestKitSupport {

  private static final AtomicInteger calls = new AtomicInteger();
  private static final TestModelProvider model = new TestModelProvider();

  @Override
  protected TestKit.Settings testKitSettings() {
    // the request only fails if the agent does not reach the mock
    model.fixedResponse("ok");
    return TestKit.Settings.DEFAULT
        .withModelProvider(RemoteMcpNamedTestAgent.class, model)
        .withMockedMcpServer(
            MockMcpServer.named("weather")
                .withTool("forecast", "Forecast", arguments -> "" + calls.incrementAndGet()))
        .withAdditionalConfig(
            ConfigFactory.parseString(
                "akka.javasdk.agent.mcp-client.servers.weather.url = \"http://localhost:1/mcp\""));
  }

  @Test
  public void shouldUseTheAdditionalConfigInsteadOfTheMock() {
    assertThatThrownBy(
            () ->
                componentClient
                    .forAgent()
                    .inSession(UUID.randomUUID().toString())
                    .method(RemoteMcpNamedTestAgent::query)
                    .invoke("what is the weather?"))
        .isInstanceOf(RuntimeException.class);
    assertThat(calls).hasValue(0);
  }
}
