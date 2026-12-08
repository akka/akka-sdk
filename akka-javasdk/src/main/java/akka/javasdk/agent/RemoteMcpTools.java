/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.agent;

import akka.annotation.DoNotInherit;
import akka.http.javadsl.model.HttpHeader;
import akka.javasdk.impl.agent.RemoteMcpToolsImpl;
import java.time.Duration;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Configuration for accessing tools from remote Model Context Protocol (MCP) servers.
 *
 * <p>MCP servers provide tools that agents can use to extend their capabilities. This class allows
 * agents to connect to remote MCP servers and use their tools, including third-party services and
 * other Akka services with MCP endpoints.
 *
 * <p><strong>Security:</strong> When using MCP endpoints in other Akka services, service ACLs apply
 * just like for HTTP and gRPC endpoints. For third-party MCP servers, use HTTPS and appropriate
 * authentication headers.
 *
 * <p><strong>Tool Filtering:</strong> You can control which tools from the MCP server are available
 * to the agent using tool name filters or explicit allow lists.
 *
 * <p>Not for user extension, create instances using {@link #fromServer(String)}, {@link
 * #fromService(String)} or {@link #named(String)}.
 */
@DoNotInherit
public interface RemoteMcpTools {

  /**
   * @param serverUri A URI to the remote MCP HTTP server, for example "https://example.com/sse" or
   *     "https://example.com/mcp
   */
  static RemoteMcpTools fromServer(String serverUri) {
    return new RemoteMcpToolsImpl(serverUri);
  }

  /**
   * @param serviceName A service name of another Akka service with an MCP endpoint in the default
   *     path {@code /mcp}
   */
  static RemoteMcpTools fromService(String serviceName) {
    return new RemoteMcpToolsImpl("http://" + serviceName + "/mcp");
  }

  /**
   * The tools of a remote MCP server that the configuration of the service defines, with its URL,
   * its credentials and its timeout. The runtime adds the credentials to the requests.
   *
   * <p>Define the server in {@code akka.javasdk.agent.mcp-client.servers.<serverName>}. A request
   * to a server that the configuration does not define fails.
   *
   * @param serverName The name of the server in the configuration
   */
  static RemoteMcpTools named(String serverName) {
    return RemoteMcpToolsImpl.named(serverName);
  }

  /**
   * Define a filter to select what discovered tool names are passed on to the chat model. Names
   * that are filtered will not be described to the model and will not allow calls. Will override a
   * previous call to {@link #withAllowedToolNames(Set)}.
   *
   * <p>By default, all tools are allowed.
   */
  RemoteMcpTools withToolNameFilter(Predicate<String> toolNameFilter);

  /**
   * Define a set of allowed tool names. Will override a previously defined {@link
   * #withToolNameFilter(Predicate)}
   *
   * <p>By default, all tools are allowed.
   */
  RemoteMcpTools withAllowedToolNames(Set<String> allowedToolNames);

  /**
   * Define a set of allowed tool names. Will override a previously defined {@link
   * #withToolNameFilter(Predicate)}
   *
   * <p>By default, all tools are allowed.
   */
  RemoteMcpTools withAllowedToolNames(String allowedToolName, String... moreAllowedToolNames);

  /**
   * Specify an interceptor that has the capability to allow or deny calls (by throwing an
   * exception) and also to modify and filter input to the MCP server tool.
   */
  RemoteMcpTools withToolInterceptor(ToolInterceptor interceptor);

  /**
   * @param header A header that should be passed with each call to the MCP server, for example some
   *     authentication token in an {@link akka.http.javadsl.model.headers.OAuth2BearerToken}
   */
  RemoteMcpTools addClientHeader(HttpHeader header);

  /**
   * @param timeout A max time any MCP request may take before it is failed. If not specified, the
   *     {@code request-timeout} of a server of the configuration applies, see {@link #named}, and
   *     otherwise a default timeout of 20s.
   */
  RemoteMcpTools withTimeout(Duration timeout);

  /**
   * Context details about the intercepted MCP tool call.
   *
   * <p>Not for user extension.
   */
  @DoNotInherit
  interface ToolInterceptorContext {
    /**
     * @return The name of the tool on the MCP server. When the runtime renames a tool for the model
     *     because of a name clash, this is still the name on the MCP server.
     */
    String toolName();

    /**
     * @return true when the MCP server reported the tool call result as an error. Always false in
     *     {@link ToolInterceptor#interceptRequest(ToolInterceptorContext, String)}.
     */
    default boolean isError() {
      return false;
    }
  }

  interface ToolInterceptor {
    /**
     * Intercept calls to tools before they are executed, disallowing the call based on the payload
     * can be done by throwing an exception, modifying the payload is also possible. When modifying
     * the payload, you need to make sure the payload still fulfills the schema of the tool with
     * required fields and correct field types.
     *
     * <p>The ledger records the returned arguments as the arguments of the tool call. Returning
     * {@code null} fails the tool call.
     *
     * @param context Details about the intercepted tool call
     * @param requestPayloadJson The tool request payload in a Json string.
     */
    default String interceptRequest(ToolInterceptorContext context, String requestPayloadJson) {
      return requestPayloadJson;
    }

    /**
     * Intercept responses from MCP tools, disallowing the call based on the result can be done by
     * throwing an exception, modifying the result is also possible. When modifying the result, you
     * need to make sure the payload still is something the model will understand.
     *
     * <p>The runtime calls this method for each result that the MCP server returns, including an
     * error result. {@link ToolInterceptorContext#isError()} is true for an error result. The
     * returned text keeps the error flag of the original result, and the interceptor cannot change
     * the flag. A tool call that fails without a result, for example on a timeout, does not reach
     * this method.
     *
     * <p>Returning {@code null} fails the tool call.
     *
     * @param context Details about the intercepted tool call
     * @param requestPayloadJson The request payload as passed to the MCP tool (possibly modified by
     *     {@link #interceptRequest(ToolInterceptorContext, String)})
     */
    default String interceptResponse(
        ToolInterceptorContext context, String requestPayloadJson, String responsePayload) {
      return responsePayload;
    }
    ;
  }
}
