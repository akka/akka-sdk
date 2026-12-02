/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import akka.javasdk.testkit.TestKit;
import akkajavasdk.Junit5LogCapturing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(Junit5LogCapturing.class)
public class A2aAutonomousAgentStartupTest {

  @Test
  public void shouldFailStartupForRemoteA2aAgentWithoutCardUrl() {
    // a2a-claims-autonomous-agent uses the remote agent claims
    TestKit testKit =
        new TestKit(
            TestKit.Settings.DEFAULT
                .withEphemeralPort()
                .withAdditionalConfig(
                    "akka.javasdk.agent.a2a-client.agents.claims.card-url = null"));

    try {
      Throwable thrown = catchThrowable(testKit::start);

      assertThat(thrown)
          .rootCause()
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("a2a-claims-autonomous-agent")
          .hasMessageContaining("agents.claims.card-url");
    } finally {
      testKit.stop();
    }
  }
}
