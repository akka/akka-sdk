/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.client;

import akka.annotation.DoNotInherit;
import akka.japi.function.Function;
import akka.japi.function.Function2;
import akka.javasdk.agent.Agent;

/** Not for user extension or instantiation, returned by the SDK component client */
@DoNotInherit
public interface AgentClientInSession {

  /**
   * Pass in an Agent command handler method reference, e.g. {@code
   * SummarizerAgent::summarizeSession}
   */
  <T, R> AgentMethodRef<R> method(Function<T, Agent.Effect<R>> methodRef);

  /** Pass in an Agent command handler method reference, e.g. {@code PlannerAgent::plan} */
  <T, A1, R> AgentMethodRef1<A1, R> method(Function2<T, A1, Agent.Effect<R>> methodRef);

  /** Pass in an Agent command handler method reference, e.g. {@code ExpertAgent::ask} */
  <T> ComponentStreamMethodRef<String> tokenStream(Function<T, Agent.StreamEffect> methodRef);

  /**
   * Pass in an Agent command handler method reference, e.g. {@code ExpertAgent::ask}
   *
   * @param <A1> the type of parameter expected by the call
   */
  <T, A1> ComponentStreamMethodRef1<A1, String> tokenStream(
      Function2<T, A1, Agent.StreamEffect> methodRef);

  /**
   * Agents can be called based on the id without knowing the exact agent class or lambda of the
   * agent method by using the {{@code dynamicCall}} of the component client.
   *
   * <pre>{@code
   * var response =
   *   componentClient
   *     .forAgent().inSession(sessionId)
   *     .dynamicCall(agentId)
   *     .invoke(request);
   * }</pre>
   *
   * @param agentId the componentId of the agent
   * @param <A1> the type of parameter expected by the call
   * @param <R> the return type of the call
   */
  <A1, R> DynamicMethodRef<A1, R> dynamicCall(String agentId);

  /**
   * Set the external id of the calls that the returned client makes. Use an id of another system,
   * such as the id of a phone call, to find the records of a run later.
   *
   * <p>The runtime writes the external id on the ledger records of the agent that runs in the call,
   * and on the records of the calls that this agent makes. Read the records with {@link
   * akka.javasdk.ledger.LedgerClient#getExternalIdRecords(String)}.
   *
   * <p>An external id that the incoming request already carries stays in place. The returned client
   * then makes its calls with that id.
   *
   * <p>A second call of this method replaces the external id of the first call.
   *
   * @param externalId the external id, at most 256 characters and without the null character U+0000
   * @return a client that makes its calls with the external id
   * @throws IllegalArgumentException if the external id is empty, is longer than 256 characters or
   *     holds the null character U+0000
   * @throws NullPointerException if {@code externalId} is null
   */
  AgentClientInSession withExternalId(String externalId);
}
