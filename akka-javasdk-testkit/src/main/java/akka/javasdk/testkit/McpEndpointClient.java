/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit;

import akka.annotation.DoNotInherit;
import akka.javasdk.JsonSupport;
import akka.javasdk.annotations.mcp.ToolAnnotation;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A client for one MCP endpoint of the service under test. It sends the requests over HTTP, so the
 * ACL and JWT rules of the endpoint apply. Get it with {@link TestKit#getMcpEndpointClient(Class)}.
 *
 * <p>The methods throw {@link McpClientException} when the service does not answer with a result,
 * for example for an unknown tool or a request that an ACL rejects.
 *
 * <p>Not for user extension, instances provided by the testkit.
 */
@DoNotInherit
public interface McpEndpointClient {

  /**
   * @return A client that also sends this header, for example {@code Authorization} with a JWT. It
   *     replaces an earlier header of the same name.
   */
  McpEndpointClient withHeader(String name, String value);

  /** The information that the endpoint returns when a client initializes. */
  ServerInfo serverInfo();

  List<Tool> listTools();

  /** Call a tool without arguments. */
  ToolResult callTool(String name);

  /**
   * @param name The name of the tool.
   * @param arguments The arguments by parameter name. The values are serialized to JSON.
   */
  ToolResult callTool(String name, Map<String, ?> arguments);

  List<Resource> listResources();

  List<ResourceTemplate> listResourceTemplates();

  /**
   * @param uri The URI of a resource, or a URI that matches a resource template.
   */
  ResourceContents readResource(String uri);

  List<Prompt> listPrompts();

  PromptResult getPrompt(String name, Map<String, String> arguments);

  record ServerInfo(String name, String version, Optional<String> instructions) {}

  /**
   * @param inputSchema The JSON schema of the arguments.
   * @param outputSchema The JSON schema of the result, for a tool with structured output.
   */
  record Tool(
      String name,
      String description,
      String inputSchema,
      Optional<String> outputSchema,
      Set<ToolAnnotation> annotations) {}

  /**
   * @param text The result of the tool, or the error message when the tool failed. A result that is
   *     not a {@code String} is JSON.
   * @param isError True when the tool failed, or a required argument was missing.
   */
  record ToolResult(String text, boolean isError) {

    /**
     * Parse the JSON of the result. A tool that returns a list or an array has an object with a
     * {@code result} field as its result. Use {@link #text()} for a tool that returns a {@code
     * String}.
     */
    public <T> T as(Class<T> type) {
      if (isError) throw new IllegalStateException("The tool call failed: " + text);
      try {
        return JsonSupport.getObjectMapper().readValue(text, type);
      } catch (JsonProcessingException e) {
        throw new IllegalArgumentException(
            "Could not parse the tool result as " + type.getName() + ": " + text, e);
      }
    }
  }

  record Resource(
      String uri, String name, Optional<String> description, Optional<String> mimeType) {}

  record ResourceTemplate(
      String uriTemplate, String name, Optional<String> description, Optional<String> mimeType) {}

  /**
   * @param text The content of a text resource.
   * @param blob The content of a binary resource.
   */
  record ResourceContents(
      String uri, Optional<String> mimeType, Optional<String> text, Optional<byte[]> blob) {}

  record Prompt(String name, Optional<String> description, List<Argument> arguments) {}

  record Argument(String name, Optional<String> description, boolean required) {}

  record PromptResult(List<Message> messages) {}

  record Message(String role, String text) {}
}
