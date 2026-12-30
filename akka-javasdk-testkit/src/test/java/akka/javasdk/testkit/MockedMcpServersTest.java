/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import akka.javasdk.JsonSupport;
import akka.javasdk.testkit.impl.MockedMcpServers;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class MockedMcpServersTest {

  private static final HttpClient client = HttpClient.newHttpClient();
  private static final String CITY_SCHEMA =
      "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}},\"required\":[\"city\"]}";
  private static MockedMcpServers servers;
  private static URI uri;

  @BeforeAll
  public static void start() {
    servers =
        MockedMcpServers.start(
            List.of(
                MockMcpServer.named("weather")
                    .withTool("echo", null, arguments -> arguments)
                    .withTool("nothing", "Returns null", arguments -> null)
                    .withTool(
                        "later",
                        "Returns a future",
                        arguments -> CompletableFuture.completedFuture("late"))
                    .withTool(
                        "task",
                        "Returns a Java future",
                        arguments -> new FutureTask<>(() -> "late"))
                    .withTool(
                        "scalaLater",
                        "Returns a Scala future",
                        arguments -> scala.concurrent.Future$.MODULE$.successful("late"))
                    .withTool(
                        "failing",
                        "Fails without a message",
                        arguments -> {
                          throw new UnsupportedOperationException();
                        })
                    .withTool("forecast", "Forecast", CITY_SCHEMA, arguments -> "sunny")));
    uri =
        URI.create(servers.config().getString("akka.javasdk.agent.mcp-client.servers.weather.url"));
  }

  @AfterAll
  public static void stop() {
    servers.stop();
  }

  @Test
  public void shouldAcceptANotificationWithoutAResponse() throws Exception {
    var response = post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");

    assertThat(response.statusCode()).isEqualTo(202);
    assertThat(response.body()).isEmpty();
  }

  @Test
  public void shouldNotAllowGet() throws Exception {
    var response =
        client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());

    assertThat(response.statusCode()).isEqualTo(405);
  }

  @Test
  public void shouldListAToolWithoutADescription() throws Exception {
    var tool = request("tools/list", "{}").path("result").path("tools").get(0);

    assertThat(tool.path("description").asText()).isEmpty();
  }

  @Test
  public void shouldListTheInputSchemaOfATool() throws Exception {
    var tools = request("tools/list", "{}").path("result").path("tools");
    var tool =
        StreamSupport.stream(tools.spliterator(), false)
            .filter(t -> t.path("name").asText().equals("forecast"))
            .findFirst()
            .orElseThrow();

    assertThat(tool.path("inputSchema"))
        .isEqualTo(JsonSupport.getObjectMapper().readTree(CITY_SCHEMA));
  }

  @Test
  public void shouldConfigureANameWithADot() {
    var dotted = MockedMcpServers.start(List.of(MockMcpServer.named("tools.v2")));
    try {
      assertThat(
              dotted.config().getString("akka.javasdk.agent.mcp-client.servers.\"tools.v2\".url"))
          .endsWith("/tools.v2/mcp");
    } finally {
      dotted.stop();
    }
  }

  @Test
  public void shouldReplaceTheUrlOfAServiceAndOfAServer() {
    var mocked =
        MockedMcpServers.start(
            List.of(
                MockMcpServer.forService("Weather"),
                MockMcpServer.forServer("https://example.com/Alerts/sse"),
                MockMcpServer.named("by-url")));
    try {
      assertThat(mocked.urlFor("http://weather/mcp")).endsWith("/by-url/0/mcp");
      assertThat(mocked.urlFor("HTTPS://EXAMPLE.COM/alerts/SSE")).endsWith("/by-url/1/mcp");
      assertThat(mocked.urlFor("https://example.com/alerts/sse/"))
          .isEqualTo("https://example.com/alerts/sse/");
      assertThat(mocked.config().root().get("akka").toString()).doesNotContain("example.com");
    } finally {
      mocked.stop();
    }
  }

  @Test
  public void shouldPassAnEmptyObjectWhenTheCallHasNoArguments() throws Exception {
    var result = call("echo");

    assertThat(result.path("content").get(0).path("text").asText()).isEqualTo("{}");
    assertThat(result.path("isError").asBoolean()).isFalse();
  }

  @Test
  public void shouldReturnAnErrorResultForAResultThatIsNotAllowed() throws Exception {
    assertError("nothing", "returned null");
    assertError("later", "returned a future");
    assertError("task", "returned a future");
    assertError("scalaLater", "returned a future");
    assertError("failing", "UnsupportedOperationException");
  }

  @Test
  public void shouldAnswerWithTheProtocolVersionOfTheClient() throws Exception {
    var result = request("initialize", "{\"protocolVersion\":\"2025-06-18\"}").path("result");

    assertThat(result.path("protocolVersion").asText()).isEqualTo("2025-06-18");
    assertThat(result.path("serverInfo").path("name").asText()).isEqualTo("weather");
  }

  @Test
  public void shouldRejectAnUnknownMethod() throws Exception {
    var error = request("resources/list", "{}").path("error");

    assertThat(error.path("code").asInt()).isEqualTo(-32601);
  }

  @Test
  public void shouldRejectAnUnknownTool() throws Exception {
    var error = request("tools/call", "{\"name\":\"other\"}").path("error");

    assertThat(error.path("code").asInt()).isEqualTo(-32602);
  }

  private void assertError(String tool, String text) throws Exception {
    var result = call(tool);
    assertThat(result.path("isError").asBoolean()).isTrue();
    assertThat(result.path("content").get(0).path("text").asText()).contains(text);
  }

  private JsonNode call(String tool) throws Exception {
    return request("tools/call", "{\"name\":\"" + tool + "\"}").path("result");
  }

  private JsonNode request(String method, String params) throws Exception {
    var body =
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}";
    return JsonSupport.getObjectMapper().readTree(post(body).body());
  }

  private HttpResponse<String> post(String body) throws IOException, InterruptedException {
    var request = HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.ofString(body));
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
