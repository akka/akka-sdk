/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.agent;

import akka.annotation.DoNotInherit;
import akka.javasdk.Tracing;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * A guardrail that decides whether a tool call may be dispatched.
 *
 * <p>An implementation has a public constructor, optionally taking a {@link GuardrailContext}
 * parameter, which gives access to the guardrail's configured name and config section. The per-call
 * data is delivered to {@link #decide} via {@link CallContext}. Guardrails are enabled via
 * configuration; see the agent documentation.
 *
 * <p>The runtime shares one instance across concurrent calls from different sessions and agents. An
 * implementation must be thread safe.
 */
public non-sealed interface ToolCallGuardrail extends Guardrail {

  /**
   * Where the called tool runs: {@link FunctionTool}, {@link RemoteMcp}, {@link RemoteA2a} or
   * {@link Unknown}.
   *
   * <p>A later SDK version can add kinds. A {@code switch} over the origin needs a {@code default}
   * case, as a guardrail compiled against an earlier version fails with a {@code MatchException} on
   * a kind that it does not know.
   */
  sealed interface ToolOrigin {

    /** A function tool of the agent. */
    record FunctionTool() implements ToolOrigin {}

    /**
     * A tool on a remote MCP server.
     *
     * @param endpoint the URI of the MCP server. For {@link RemoteMcpTools#fromServer} it is the
     *     URI you pass. For {@link RemoteMcpTools#fromService} it is {@code
     *     http://<service-name>/mcp}. For {@link RemoteMcpTools#named} it is the scheme, the host
     *     and the port of the server only, as its URL can hold a key. {@link #toString} leaves out
     *     the user info, the query and the fragment.
     * @param serverName the name of the server in the configuration, for {@link
     *     RemoteMcpTools#named}. Empty otherwise.
     */
    record RemoteMcp(String endpoint, Optional<String> serverName) implements ToolOrigin {
      public RemoteMcp {
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(serverName, "serverName");
      }

      /** A server that is not a server of the configuration. */
      public RemoteMcp(String endpoint) {
        this(endpoint, Optional.empty());
      }

      @Override
      public String toString() {
        return "RemoteMcp[endpoint="
            + withoutCredentials(endpoint)
            + serverName.map(name -> ", serverName=" + name).orElse("")
            + "]";
      }

      private static String withoutCredentials(String endpoint) {
        try {
          URI uri = new URI(endpoint);

          // An endpoint without a scheme, such as localhost:8080/mcp, parses as an opaque URI.
          if (uri.isOpaque()) {
            URI withoutScheme = new URI("//" + endpoint);
            return hostAndPort(withoutScheme) + rawPath(withoutScheme);
          }

          String scheme = uri.getScheme() == null ? "" : uri.getScheme() + ":";
          String authority = uri.getRawAuthority() == null ? "" : "//" + hostAndPort(uri);
          return scheme + authority + rawPath(uri);

        } catch (URISyntaxException e) {
          return "<invalid URI>";
        }
      }

      private static String hostAndPort(URI uri) {
        String authority = uri.getRawAuthority();
        return authority == null ? "" : authority.substring(authority.lastIndexOf('@') + 1);
      }

      private static String rawPath(URI uri) {
        return uri.getRawPath() == null ? "" : uri.getRawPath();
      }
    }

    /**
     * A skill of a remote A2A agent.
     *
     * @param agentName the logical name of the remote agent, as you pass it to {@link
     *     RemoteA2aAgent#named}
     * @param skillId the id of the skill in the agent card of the remote agent
     */
    record RemoteA2a(String agentName, String skillId) implements ToolOrigin {
      public RemoteA2a {
        Objects.requireNonNull(agentName, "agentName");
        Objects.requireNonNull(skillId, "skillId");
      }
    }

    /** An origin that this version of the SDK does not know. */
    record Unknown() implements ToolOrigin {}
  }

  /**
   * Per-call context passed to a {@link ToolCallGuardrail} during {@link ToolCallGuardrail#decide}.
   *
   * <p>Carries data about the specific tool call being checked.
   *
   * <p>For construction-time data that doesn't change per call (the guardrail's configured name and
   * its config section) accept a {@link GuardrailContext} parameter in the constructor.
   */
  @DoNotInherit
  public interface CallContext {

    /** The id of the agent performing the tool call. */
    String agentId();

    /**
     * The name of the tool about to be called. For an MCP tool, the name on the MCP server. For a
     * skill of a remote A2A agent, the skill id.
     */
    String toolName();

    /**
     * The id of the tool call, correlating it with the model's tool-call request. Never null, but
     * empty when the model provider does not assign one.
     */
    String toolCallId();

    /**
     * The raw JSON arguments of the tool call. For an MCP tool with a {@link
     * RemoteMcpTools.ToolInterceptor}, the arguments that {@link
     * RemoteMcpTools.ToolInterceptor#interceptRequest} returns.
     */
    String arguments();

    /** The session id of the interaction. */
    String sessionId();

    /** Where the called tool runs. */
    ToolOrigin origin();

    /**
     * The decisions of earlier evaluation points of the same interaction, oldest first. It never
     * holds decisions of this tool call, or of other tool calls of the same model response. The
     * list is unmodifiable.
     */
    List<PriorDecision> priorDecisions();

    /**
     * Provides access to tracing for custom application-specific tracing.
     *
     * <p>Spans started through this are parented to the tool call being checked, so work the
     * guardrail performs (e.g. calling external or internal components) shows up under the
     * interaction's trace.
     *
     * @return tracing interface for custom tracing
     */
    Tracing tracing();
  }

  /**
   * Decides whether the tool call described by {@code ctx} may be dispatched.
   *
   * <p>Use {@link Decision.Deny} to refuse the call. Returning {@link Decision.Fail} and throwing
   * are equivalent: both mean the guardrail reached no verdict, which is distinct from refusing the
   * call.
   *
   * <p>This is the method to implement. It may block: guardrails are always evaluated on virtual
   * threads.
   *
   * @return the decision
   */
  Decision decide(CallContext ctx);

  /**
   * Async variant of {@link #decide}, for implementations that prefer composing futures.
   *
   * <p>The default implementation delegates to {@link #decide}. When this method is overridden,
   * {@link #decide} is no longer used, and it is then safe to have it throw {@link
   * UnsupportedOperationException} or return {@code null}.
   *
   * <p>Completing with {@link Decision.Fail}, failing the returned stage, and throwing are
   * equivalent: all three mean the guardrail reached no verdict, which is distinct from refusing
   * the call.
   *
   * @return a CompletionStage with the decision
   */
  default CompletionStage<Decision> decideAsync(CallContext ctx) {
    return CompletableFuture.completedFuture(decide(ctx));
  }
}
