/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import akka.javasdk.Principal;
import akka.javasdk.annotations.mcp.ToolAnnotation;
import akka.javasdk.testkit.McpClientException;
import akka.javasdk.testkit.McpEndpointClient;
import akka.javasdk.testkit.TestKitSupport;
import akkajavasdk.components.mcp.JwtMcpEndpoint;
import akkajavasdk.components.mcp.SecuredMcpEndpoint;
import akkajavasdk.components.mcp.TestMcpEndpoint;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(Junit5LogCapturing.class)
public class McpEndpointClientTest extends TestKitSupport {

  public record Weather(String city, int tempC) {}

  public record WeatherList(List<Weather> result) {}

  private McpEndpointClient mcp() {
    return testKit.getMcpEndpointClient(TestMcpEndpoint.class);
  }

  private McpEndpointClient secured(Principal principal) {
    return testKit.getMcpEndpointClient(SecuredMcpEndpoint.class, principal);
  }

  @Test
  public void serverInfo() {
    assertThat(secured(Principal.localService("allowed-service")).serverInfo())
        .isEqualTo(
            new McpEndpointClient.ServerInfo("secured", "1.2.3", Optional.of("Only for services")));
    assertThat(mcp().serverInfo())
        .isEqualTo(new McpEndpointClient.ServerInfo("test", "", Optional.empty()));
  }

  @Test
  public void listTools() {
    var tools = mcp().listTools();
    assertThat(tools).extracting(McpEndpointClient.Tool::name).contains("echo", "weather", "ping");

    var weather = tools.stream().filter(t -> t.name().equals("weather")).findFirst().orElseThrow();
    assertThat(weather.description()).isEqualTo("Structured weather tool");
    assertThat(weather.inputSchema()).contains("\"city\"");
    assertThat(weather.outputSchema()).hasValueSatisfying(s -> assertThat(s).contains("tempC"));
    assertThat(weather.annotations()).isEmpty();

    assertThat(secured(Principal.localService("allowed-service")).listTools())
        .singleElement()
        .satisfies(
            tool ->
                assertThat(tool.annotations())
                    .isEqualTo(Set.of(ToolAnnotation.ReadOnly, ToolAnnotation.ClosedWorld)));
  }

  @Test
  public void callTools() {
    assertThat(mcp().callTool("echo", Map.of("echo", "hello")))
        .isEqualTo(new McpEndpointClient.ToolResult("hello", false));
    assertThat(mcp().callTool("answer").as(Integer.class)).isEqualTo(42);
    assertThat(mcp().callTool("weather", Map.of("city", "Leuven")).as(Weather.class))
        .isEqualTo(new Weather("Leuven", 20));
    assertThat(mcp().callTool("weatherList").as(WeatherList.class).result()).hasSize(2);
  }

  @Test
  public void failingTool() {
    var result = mcp().callTool("fail", Map.of("reason", "broken"));
    assertThat(result.isError()).isTrue();
    assertThat(result.text()).contains("failed: broken");
    assertThatThrownBy(() -> result.as(Weather.class)).isInstanceOf(IllegalStateException.class);

    var missing = mcp().callTool("echo");
    assertThat(missing.isError()).isTrue();
    assertThat(missing.text()).contains("Missing required tool parameter [echo]");
  }

  @Test
  public void resources() {
    assertThat(mcp().listResources())
        .extracting(McpEndpointClient.Resource::uri)
        .containsExactlyInAnyOrder("file:///example.pdf", "file:///example.txt");
    assertThat(mcp().listResourceTemplates())
        .containsExactly(
            new McpEndpointClient.ResourceTemplate(
                "file:///dynamic/{path}",
                "Dynamic resource",
                Optional.empty(),
                Optional.of("text/plain")));

    var text = mcp().readResource("file:///dynamic/a.txt");
    assertThat(text.text()).contains("This is a dynamic resource for a.txt");
    assertThat(text.blob()).isEmpty();

    var binary = mcp().readResource("file:///example.pdf");
    assertThat(binary.mimeType()).contains("application/pdf");
    assertThat(binary.text()).isEmpty();
    assertThat(new String(binary.blob().orElseThrow(), StandardCharsets.ISO_8859_1))
        .startsWith("%PDF");
  }

  @Test
  public void prompts() {
    assertThat(mcp().listPrompts())
        .containsExactly(
            new McpEndpointClient.Prompt(
                "code_review",
                Optional.of("Code review prompt"),
                List.of(
                    new McpEndpointClient.Argument(
                        "code", Optional.of("a prompt argument"), true))));

    assertThat(mcp().getPrompt("code_review", Map.of("code", "x = 1")).messages())
        .containsExactly(
            new McpEndpointClient.Message("user", "Please review this Python code:\\nx = 1"));
  }

  @Test
  public void unknownNames() {
    assertMcpError(() -> mcp().callTool("unknown"), 200, OptionalInt.of(-32002));
    assertMcpError(() -> mcp().readResource("file:///unknown"), 200, OptionalInt.of(-32002));
    assertMcpError(() -> mcp().getPrompt("unknown", Map.of()), 200, OptionalInt.of(-32002));
  }

  @Test
  public void failingResourceAndPrompt() {
    var client = secured(Principal.localService("allowed-service"));
    assertMcpError(() -> client.readResource("file:///broken"), 200, OptionalInt.of(-32603));
    assertMcpError(() -> client.getPrompt("brokenPrompt", Map.of()), 200, OptionalInt.of(-32603));
  }

  @Test
  public void aclByPrincipal() {
    assertThat(secured(Principal.localService("allowed-service")).callTool("header").isError())
        .isFalse();
    // the service itself passes an ACL that only allows another service
    assertThat(secured(Principal.SELF).callTool("header").isError()).isFalse();
    assertMcpError(
        () -> secured(Principal.localService("other-service")).listTools(),
        403,
        OptionalInt.empty());
    assertMcpError(() -> secured(Principal.INTERNET).listTools(), 403, OptionalInt.empty());
    assertMcpError(
        () -> testKit.getMcpEndpointClient(SecuredMcpEndpoint.class).listTools(),
        403,
        OptionalInt.empty());
  }

  @Test
  public void headers() {
    var client = secured(Principal.localService("allowed-service"));
    var withHeader = client.withHeader("X-Test", "first").withHeader("x-test", "second");

    assertThat(withHeader.callTool("header").text()).isEqualTo("second");
    assertThat(client.callTool("header").text()).isEqualTo("none");
    // replaces the protocol version of the client
    assertMcpError(
        () -> client.withHeader("mcp-protocol-version", "1999-01-01").listTools(),
        400,
        OptionalInt.empty());
  }

  @Test
  public void jwt() {
    var client = testKit.getMcpEndpointClient(JwtMcpEndpoint.class);
    var token =
        "Bearer "
            + encode("{\"alg\":\"none\"}")
            + "."
            + encode("{\"iss\":\"my-issuer-123\",\"sub\":\"alice\"}");

    assertThat(client.withHeader("Authorization", token).callTool("subject").text())
        .isEqualTo("alice");
    var rejected = catchThrowableOfType(McpClientException.class, () -> client.callTool("subject"));
    assertThat(rejected.httpStatus()).isEqualTo(400);
  }

  @Test
  public void notAnMcpEndpoint() {
    assertThatThrownBy(() -> testKit.getMcpEndpointClient(String.class))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("@McpEndpoint");
  }

  private static String encode(String json) {
    return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
  }

  private static void assertMcpError(Runnable call, int httpStatus, OptionalInt errorCode) {
    var error = catchThrowableOfType(McpClientException.class, call::run);
    assertThat(error).isNotNull();
    assertThat(error.httpStatus()).isEqualTo(httpStatus);
    assertThat(error.errorCode()).isEqualTo(errorCode);
  }
}
