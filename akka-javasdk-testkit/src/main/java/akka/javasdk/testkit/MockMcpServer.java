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
import java.util.function.Function;

/**
 * A mock of a remote MCP server for tests. Register it with {@link
 * TestKit.Settings#withMockedMcpServer(MockMcpServer)}.
 *
 * <p>The testkit serves the tools of the mock and answers calls to them. It also sets the
 * configuration of the server name, so {@code RemoteMcpTools.named(name)} in the service under test
 * reaches the mock, without any other configuration. For the name of the mock, the testkit replaces
 * the authentication that the configuration of the service has, as the mock is plain HTTP.
 *
 * <p>The mock only replaces a server that the agent uses by name. It does not replace a server of
 * {@code RemoteMcpTools.fromServer} or {@code RemoteMcpTools.fromService}.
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
  private final List<Tool> tools;

  private MockMcpServer(String name, List<Tool> tools) {
    this.name = name;
    this.tools = tools;
  }

  /**
   * @param name The name of the remote server, as in {@code RemoteMcpTools.named(name)}.
   */
  public static MockMcpServer named(String name) {
    if (name == null || !name.matches("[A-Za-z0-9._-]+") || name.equals(".") || name.equals(".."))
      throw new IllegalArgumentException(
          "name must only have letters, digits, '.', '_' and '-', but was [" + name + "]");
    return new MockMcpServer(name, List.of());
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
    return new MockMcpServer(this.name, Collections.unmodifiableList(updated));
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

  /** INTERNAL API */
  @InternalApi
  public List<Tool> tools() {
    return tools;
  }
}
