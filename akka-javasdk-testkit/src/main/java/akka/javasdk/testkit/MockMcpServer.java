/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit;

import akka.annotation.InternalApi;
import akka.javasdk.JsonSupport;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * A mock of a remote MCP server for tests. Register it with {@link
 * TestKit.Settings#withMockedMcpServer(MockMcpServer)}.
 *
 * <p>The testkit serves the tools of the mock and answers calls to them. Create the mock for the
 * way the agent refers to the server:
 *
 * <ul>
 *   <li>{@link #named(String)} for {@code RemoteMcpTools.named}. The testkit sets the configuration
 *       of the server name. It replaces the authentication that the service has for that name, as
 *       the mock is plain HTTP.
 *   <li>{@link #forService(String)} for {@code RemoteMcpTools.fromService}. The mock does not check
 *       the access control of the other service.
 *   <li>{@link #forServer(String)} for {@code RemoteMcpTools.fromServer}.
 * </ul>
 *
 * <p>A guardrail, and an error from a tool call, see the URL of the mock as the endpoint of the
 * server, not the URL that the mock replaces.
 *
 * <p>A tool handler receives the arguments of the call as a JSON object and returns the result. A
 * {@code String} is the text of the result. Any other object, such as a record, is serialized to
 * JSON with {@link akka.javasdk.JsonSupport}. The mock returns an error result when the handler
 * throws, returns {@code null}, returns a {@code CompletionStage} or a {@code Future}, or returns
 * an object that {@code JsonSupport} cannot serialize, such as a protobuf message.
 *
 * <p>The order of the fields and the format of numbers in the arguments can differ from what the
 * model sent. Parse the arguments before you compare them. An assertion that fails in a handler
 * does not fail the test, so assert on the arguments in the test method. The mock does not check
 * the arguments against the input schema of the tool. Handlers can run concurrently, so state that
 * they share with the test must be thread-safe.
 */
public final class MockMcpServer {

  /** INTERNAL API: A tool of the mock. */
  @InternalApi
  public record Tool(
      String name, String description, String inputSchema, Function<String, ?> handler) {}

  private static final String NO_PARAMETERS_SCHEMA = "{\"type\":\"object\",\"properties\":{}}";

  private final String name;
  private final String url;
  private final List<Tool> tools;

  private MockMcpServer(String name, String url, List<Tool> tools) {
    this.name = name;
    this.url = url;
    this.tools = tools;
  }

  /**
   * @param name The name of the remote server, as in {@code RemoteMcpTools.named(name)}.
   */
  public static MockMcpServer named(String name) {
    requireName("name", name);
    return new MockMcpServer(name, null, List.of());
  }

  /**
   * A mock of the MCP endpoint of another Akka service.
   *
   * @param serviceName The name of the service, as in {@code
   *     RemoteMcpTools.fromService(serviceName)}. The case of letters does not matter.
   */
  public static MockMcpServer forService(String serviceName) {
    requireName("serviceName", serviceName);
    return new MockMcpServer(serviceName, "http://" + serviceName + "/mcp", List.of());
  }

  /**
   * A mock of the MCP server at a URL.
   *
   * @param serverUri The URL, as in {@code RemoteMcpTools.fromServer(serverUri)}. The whole URL
   *     must match, but the case of letters does not matter.
   */
  public static MockMcpServer forServer(String serverUri) {
    if (serverUri == null || !serverUri.matches("(?i)https?://\\S+"))
      throw new IllegalArgumentException(
          "serverUri must be an http or https URL, but was [" + serverUri + "]");
    return new MockMcpServer(serverUri, serverUri, List.of());
  }

  private static void requireName(String parameter, String value) {
    if (value == null
        || !value.matches("[A-Za-z0-9._-]+")
        || value.equals(".")
        || value.equals(".."))
      throw new IllegalArgumentException(
          parameter + " must only have letters, digits, '.', '_' and '-', but was [" + value + "]");
  }

  /**
   * Add a tool without declared parameters. A later tool with the same name replaces the earlier
   * one.
   *
   * @param name The name of the tool.
   * @param description The description of the tool, shown to the model.
   * @param handler Maps the arguments of the call, as a JSON object, to the result.
   */
  public MockMcpServer withTool(String name, String description, Function<String, ?> handler) {
    return withTool(name, description, NO_PARAMETERS_SCHEMA, handler);
  }

  /**
   * Add a tool with parameters. A model needs the input schema to know which arguments to send, a
   * {@link TestModelProvider} does not.
   *
   * @param name The name of the tool.
   * @param description The description of the tool, shown to the model.
   * @param inputSchema The JSON schema of the arguments, of type {@code object}.
   * @param handler Maps the arguments of the call, as a JSON object, to the result.
   */
  public MockMcpServer withTool(
      String name, String description, String inputSchema, Function<String, ?> handler) {
    if (name == null || name.isBlank())
      throw new IllegalArgumentException("name must not be empty");
    if (handler == null) throw new IllegalArgumentException("handler must not be null");
    requireObjectSchema(inputSchema);
    var updated = new ArrayList<>(tools);
    updated.removeIf(tool -> tool.name().equals(name));
    updated.add(new Tool(name, description == null ? "" : description, inputSchema, handler));
    return new MockMcpServer(this.name, url, Collections.unmodifiableList(updated));
  }

  private static void requireObjectSchema(String inputSchema) {
    var message = "inputSchema must be a JSON schema of type object, but was [" + inputSchema + "]";
    if (inputSchema == null) throw new IllegalArgumentException(message);
    try {
      JsonNode schema =
          JsonSupport.getObjectMapper()
              .reader()
              .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
              .readTree(inputSchema);
      if (!schema.path("type").asText().equals("object"))
        throw new IllegalArgumentException(message);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException(message, e);
    }
  }

  /** INTERNAL API */
  @InternalApi
  public String name() {
    return name;
  }

  /** INTERNAL API: The URL that the mock replaces, empty for a mock of a server name. */
  @InternalApi
  public Optional<String> url() {
    return Optional.ofNullable(url);
  }

  /** INTERNAL API */
  @InternalApi
  public boolean sameServer(MockMcpServer other) {
    return url == null
        ? other.url == null && name.equals(other.name)
        : url.equalsIgnoreCase(other.url);
  }

  /** INTERNAL API */
  @InternalApi
  public List<Tool> tools() {
    return tools;
  }
}
