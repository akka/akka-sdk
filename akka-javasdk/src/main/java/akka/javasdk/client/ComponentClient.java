/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.client;

import akka.annotation.DoNotInherit;
import akka.javasdk.agent.Agent;
import akka.javasdk.agent.autonomous.AutonomousAgent;

/**
 * Utility to send requests to other components by composing a call that can be executed by the
 * runtime. To compose a call:
 *
 * <ol>
 *   <li>select component type (and pass id if necessary)
 *   <li>select component method, by using Java method reference operator (::)
 *   <li>provide a request parameter (if required)
 * </ol>
 *
 * <p>Example of use on a cross-component call:
 *
 * <pre>{@code
 * public CompletionStage<Done> addItem(String cartId, ShoppingCart.LineItem item) {
 *   return componentClient.forEventSourcedEntity(cartId)
 *     .method(ShoppingCartEntity::addItem)
 *     .invokeAsync(item);
 * }
 * }</pre>
 *
 * Not for user extension, implementation provided by the SDK.
 */
@DoNotInherit
public interface ComponentClient {
  /** Select {@link akka.javasdk.timedaction.TimedAction} as a call target component. */
  TimedActionClient forTimedAction();

  /**
   * Select {@link akka.javasdk.keyvalueentity.KeyValueEntity} as a call target component.
   *
   * @param keyValueEntityId - key value entity id used to create a call. Must not be null or empty
   *     string.
   */
  KeyValueEntityClient forKeyValueEntity(String keyValueEntityId);

  /**
   * Select {@link akka.javasdk.eventsourcedentity.EventSourcedEntity} as a call target component.
   *
   * @param eventSourcedEntityId - event sourced entity id used to create a call. Must not be null
   *     or empty string.
   */
  EventSourcedEntityClient forEventSourcedEntity(String eventSourcedEntityId);

  /**
   * Select {@link akka.javasdk.workflow.Workflow} as a call target component.
   *
   * @param workflowId - workflow id used to create a call. Must not be null or empty string.
   */
  WorkflowClient forWorkflow(String workflowId);

  /** Select {@link akka.javasdk.view.View} as a call target component. */
  ViewClient forView();

  /** Select {@link Agent} as a call target component. */
  AgentClient forAgent();

  /**
   * Select an {@link AutonomousAgent} as a call target component.
   *
   * @param agentClass the autonomous agent class
   * @param agentId the instance id
   * @param <T> the autonomous agent type
   */
  <T extends AutonomousAgent> AutonomousAgentClient forAutonomousAgent(
      Class<T> agentClass, String agentId);

  /**
   * Select a task for querying its status and result.
   *
   * @param taskId the task entity ID
   */
  TaskClient forTask(String taskId);

  /**
   * Creates an {@link EvaluatorClient} to start evaluations on request with the given evaluator
   * class.
   *
   * @param evaluatorClass the evaluator class, annotated with {@link
   *     akka.javasdk.annotations.Component}
   * @return a client for starting evaluations with this evaluator
   * @throws IllegalArgumentException if the class is not an evaluator or has no component id
   * @throws NullPointerException if {@code evaluatorClass} is null
   */
  EvaluatorClient forEvaluator(Class<?> evaluatorClass);

  /**
   * Set the external id of the calls that the returned client makes. Use an id of another system,
   * such as the id of a phone call, to find the records of a run later.
   *
   * <p>The runtime writes the external id on the ledger records of the agents that run in the call,
   * and on the records of the calls that those agents make. Read the records with {@link
   * akka.javasdk.ledger.LedgerClient#getExternalIdRecords(String)}.
   *
   * <p>An external id that the incoming request already carries stays in place. The returned client
   * then makes its calls with that id.
   *
   * @param externalId the external id, at most 256 characters and without the null character U+0000
   * @return a client that makes its calls with the external id
   * @throws IllegalArgumentException if the external id is empty, is longer than 256 characters or
   *     holds the null character U+0000
   * @throws NullPointerException if {@code externalId} is null
   */
  ComponentClient withExternalId(String externalId);
}
