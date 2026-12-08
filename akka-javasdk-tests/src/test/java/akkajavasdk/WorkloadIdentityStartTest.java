/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk;

import static org.assertj.core.api.Assertions.assertThat;

import akka.javasdk.testkit.TestKit;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.typesafe.config.ConfigFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

@ExtendWith(Junit5LogCapturing.class)
public class WorkloadIdentityStartTest {

  private static final String REMOTE_AGENT =
      """
      akka.javasdk.agent.a2a-client.agents.claims {
        card-url = "https://claims.example.com/card"
        auth { type = workload-identity }
      }
      """;

  @Test
  @Timeout(value = 2, unit = TimeUnit.MINUTES)
  public void shouldStartATestWithAWarningWhenTheWorkloadIdentityTokenIsNotMounted() {
    Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    ListAppender<ILoggingEvent> logged = new ListAppender<>();
    logged.start();
    root.addAppender(logged);
    try {
      // A test has no workload identity token. The service starts, and a call to the agent fails.
      TestKit testKit =
          new TestKit(
                  TestKit.Settings.DEFAULT.withEphemeralPort().withAdditionalConfig(REMOTE_AGENT))
              .start();
      testKit.stop();
      assertThat(List.copyOf(logged.list))
          .anySatisfy(
              event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("AK-01214", "[claims]");
              });
    } finally {
      root.detachAppender(logged);
    }
  }

  @Test
  @Timeout(value = 2, unit = TimeUnit.MINUTES)
  public void shouldStartATestWithAWarningWhenACredentialHasNoValue() {
    // As for a token from an environment variable that a test does not set.
    String withoutValues =
        """
        akka.javasdk.agent.a2a-client.agents.no-token {
          card-url = "https://no-token.example.com/card"
          auth { type = bearer }
        }
        akka.javasdk.agent.mcp-client.servers.no-token-tools {
          url = "https://no-token.example.com/mcp"
          auth { type = bearer }
        }
        akka.javasdk.http-client.servers.no-token-api {
          url = "https://no-token.example.com"
          auth { type = bearer }
        }
        akka.javasdk.grpc-client.servers.no-token-rpc {
          host = "no-token.example.com"
          auth { type = bearer }
        }
        """;
    Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    ListAppender<ILoggingEvent> logged = new ListAppender<>();
    logged.start();
    root.addAppender(logged);
    try {
      TestKit testKit =
          new TestKit(
                  TestKit.Settings.DEFAULT.withEphemeralPort().withAdditionalConfig(withoutValues))
              .start();
      testKit.stop();
      assertThat(List.copyOf(logged.list))
          .anySatisfy(
              event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage())
                    .contains("remote A2A agent", "[no-token]", "auth.token");
              });
      assertThat(List.copyOf(logged.list))
          .anySatisfy(
              event ->
                  assertThat(event.getFormattedMessage())
                      .contains("remote MCP server", "[no-token-tools]", "auth.token"));
      assertThat(List.copyOf(logged.list))
          .anySatisfy(
              event ->
                  assertThat(event.getFormattedMessage())
                      .contains("remote HTTP server", "[no-token-api]", "auth.token"));
      assertThat(List.copyOf(logged.list))
          .anySatisfy(
              event ->
                  assertThat(event.getFormattedMessage())
                      .contains("remote gRPC server", "[no-token-rpc]", "auth.token"));
    } finally {
      root.detachAppender(logged);
    }
  }

  @Test
  @Timeout(value = 2, unit = TimeUnit.MINUTES)
  public void shouldStartWhenTheWorkloadIdentityTokenIsMounted(@TempDir Path tokenDir)
      throws IOException {
    Files.createDirectories(tokenDir.resolve("claims"));
    Files.writeString(tokenDir.resolve("claims").resolve("token"), "a.test.token");
    // The token directory is a setting of the runtime. A system property reaches it.
    String tokenDirProperty = "akka.runtime.remote-clients.workload-identity-token-dir";
    System.setProperty(tokenDirProperty, tokenDir.toString());
    ConfigFactory.invalidateCaches();
    Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    ListAppender<ILoggingEvent> logged = new ListAppender<>();
    logged.start();
    root.addAppender(logged);
    try {
      TestKit testKit =
          new TestKit(
                  TestKit.Settings.DEFAULT.withEphemeralPort().withAdditionalConfig(REMOTE_AGENT))
              .start();
      testKit.stop();
      // the runtime found the token, so it does not warn about a missing one
      assertThat(List.copyOf(logged.list))
          .noneSatisfy(event -> assertThat(event.getFormattedMessage()).contains("AK-01214"));
    } finally {
      root.detachAppender(logged);
      System.clearProperty(tokenDirProperty);
      ConfigFactory.invalidateCaches();
    }
  }
}
