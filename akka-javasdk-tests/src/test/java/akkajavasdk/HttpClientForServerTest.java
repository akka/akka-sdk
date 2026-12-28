/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import akka.javasdk.testkit.TestKit;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/** The HTTP servers of the configuration reach the HTTP client provider of a started service. */
@ExtendWith(Junit5LogCapturing.class)
public class HttpClientForServerTest {

  @Test
  @Timeout(value = 2, unit = TimeUnit.MINUTES)
  public void shouldCallAServerOfTheConfiguration() throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    server.createContext(
        "/api/claims/7",
        exchange -> {
          byte[] body = "claim 7".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    TestKit testKit = null;
    try {
      String config =
          "akka.javasdk.http-client.servers.claims-api.url = \"http://localhost:"
              + server.getAddress().getPort()
              + "/api\"";
      testKit =
          new TestKit(TestKit.Settings.DEFAULT.withEphemeralPort().withAdditionalConfig(config))
              .start();
      var provider = testKit.getHttpClientProvider();

      var response =
          provider
              .httpClientForServer("claims-api")
              .GET("/claims/7")
              .responseBodyAs(String.class)
              .invoke();
      assertThat(response.body()).isEqualTo("claim 7");

      assertThatThrownBy(() -> provider.httpClientForServer("not-defined"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("[not-defined]");
    } finally {
      if (testKit != null) testKit.stop();
      server.stop(0);
    }
  }
}
