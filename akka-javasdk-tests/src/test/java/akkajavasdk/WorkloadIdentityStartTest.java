/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import akka.javasdk.testkit.TestKit;
import com.typesafe.config.ConfigFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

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
  public void shouldNotStartWhenTheWorkloadIdentityTokenIsNotMounted() {
    TestKit testKit =
        new TestKit(
            TestKit.Settings.DEFAULT.withEphemeralPort().withAdditionalConfig(REMOTE_AGENT));
    Throwable thrown = catchThrowable(testKit::start);
    try {
      assertThat(thrown).isNotNull();
      String reason = allMessages(thrown);
      System.out.println("WORKLOAD-IDENTITY-START-FAILURE: " + reason);
      // The reason is in the log of the service, as AK-01214, and not in the exception.
      assertThat(reason).contains("Runtime terminated before the HTTP endpoint was bound");
    } finally {
      if (thrown == null) testKit.stop();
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
    try {
      TestKit testKit =
          new TestKit(
                  TestKit.Settings.DEFAULT.withEphemeralPort().withAdditionalConfig(REMOTE_AGENT))
              .start();
      testKit.stop();
    } finally {
      System.clearProperty(tokenDirProperty);
      ConfigFactory.invalidateCaches();
    }
  }

  private static String allMessages(Throwable thrown) {
    StringBuilder messages = new StringBuilder();
    for (Throwable t = thrown; t != null; t = t.getCause()) {
      messages.append(t.getClass().getName()).append(": ").append(t.getMessage()).append('\n');
      if (t.getCause() == t) break;
    }
    return messages.toString();
  }
}
