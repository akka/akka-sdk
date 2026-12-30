/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

public class MockMcpServerTest {

  @Test
  public void shouldKeepTheLastMockOfAName() {
    var first = MockMcpServer.named("weather").withTool("a", "A", arguments -> "first");
    var other = MockMcpServer.named("maps").withTool("b", "B", arguments -> "other");
    var second = MockMcpServer.named("weather").withTool("a", "A", arguments -> "second");

    var settings =
        TestKit.Settings.DEFAULT
            .withMockedMcpServer(first)
            .withMockedMcpServer(other)
            .withMockedMcpServer(second);

    assertThat(settings.mcpMocks).containsExactly(other, second);
  }

  @Test
  public void shouldKeepTheLastMockOfAUrl() {
    var named = MockMcpServer.named("weather");
    var service = MockMcpServer.forService("weather");
    var server = MockMcpServer.forServer("HTTP://Weather/mcp");

    var settings =
        TestKit.Settings.DEFAULT
            .withMockedMcpServer(named)
            .withMockedMcpServer(service)
            .withMockedMcpServer(server);

    assertThat(settings.mcpMocks).containsExactly(named, server);
  }

  @Test
  public void shouldRejectAnInvalidServiceNameOrUrl() {
    for (var name : new String[] {null, "", "a/b", "a:1"}) {
      assertThatThrownBy(() -> MockMcpServer.forService(name))
          .isInstanceOf(IllegalArgumentException.class);
    }
    for (var uri : new String[] {null, "", "ftp://example.com", "example.com/mcp", "http://a b"}) {
      assertThatThrownBy(() -> MockMcpServer.forServer(uri))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  public void shouldKeepTheLastToolOfAName() {
    var mock =
        MockMcpServer.named("weather")
            .withTool("forecast", "old", arguments -> "old")
            .withTool("forecast", "new", arguments -> "new");

    assertThat(mock.tools())
        .singleElement()
        .extracting(MockMcpServer.Tool::description)
        .isEqualTo("new");
  }

  @Test
  public void shouldRejectAnInputSchemaThatIsNotAnObjectSchema() {
    var mock = MockMcpServer.named("weather");

    for (var schema :
        new String[] {"not json", "{\"type\":\"string\"}", "{\"type\":\"object\"} x", "", null}) {
      assertThatThrownBy(() -> mock.withTool("forecast", "Forecast", schema, arguments -> ""))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("inputSchema");
    }
  }

  @Test
  public void shouldRejectInvalidNamesAndArguments() {
    for (var name : new String[] {null, "", "a b", "a/b", ".", ".."}) {
      assertThatThrownBy(() -> MockMcpServer.named(name))
          .isInstanceOf(IllegalArgumentException.class);
    }
    var mock = MockMcpServer.named("weather");
    assertThatThrownBy(() -> mock.withTool(" ", "Forecast", arguments -> ""))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> mock.withTool("forecast", "Forecast", null))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
