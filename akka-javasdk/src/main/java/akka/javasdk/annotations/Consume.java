/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.annotations;

import akka.javasdk.eventsourcedentity.EventSourcedEntity;
import akka.javasdk.keyvalueentity.KeyValueEntity;
import akka.javasdk.workflow.Workflow;
import java.lang.annotation.*;

/**
 * Annotation for providing ways to consume a stream of messages from Entities, other services, or
 * message broker topics.
 *
 * <p>Use on {@link akka.javasdk.consumer.Consumer} or {@link akka.javasdk.view.TableUpdater}.
 */
public @interface Consume {

  /**
   * Annotation for consuming state updates from a {@link KeyValueEntity}.
   *
   * <p>The underlying method must be declared to receive one parameter for the received state
   * changes.
   */
  @Target(ElementType.TYPE)
  @Retention(RetentionPolicy.RUNTIME)
  @Documented
  @interface FromKeyValueEntity {
    /**
     * Assign the class type of the entity one intends to consume from, which must extend {@link
     * KeyValueEntity}.
     */
    Class<? extends KeyValueEntity<?>> value();
  }

  /**
   * Annotation for consuming events from an {@link EventSourcedEntity}.
   *
   * <p>The underlying method must be declared to receive one parameter for the received events. Use
   * one method with the common event type as parameter, or several methods with different parameter
   * types corresponding to different event types.
   */
  @Target(ElementType.TYPE)
  @Retention(RetentionPolicy.RUNTIME)
  @Documented
  @interface FromEventSourcedEntity {
    /**
     * Assign the class type of the entity one intends to consume from, which must extend {@link
     * EventSourcedEntity EventSourcedEntity}.
     */
    Class<? extends EventSourcedEntity<?, ?>> value();

    /**
     * This option is only available for classes. Using it in a method has no effect.
     *
     * <p>When there is no method in the class whose input type matches the event type:
     *
     * <ul>
     *   <li>if ignoreUnknown is true the event is discarded
     *   <li>if false, an Exception is raised
     * </ul>
     *
     * <p>Be aware that true also turns off the build-time check that every event type has a
     * matching method. If you add an event type to the entity later, this class discards those
     * events without an error and never processes them.
     */
    boolean ignoreUnknown() default false;
  }

  /**
   * Annotation for consuming state updates from a {@link akka.javasdk.workflow.Workflow}.
   *
   * <p>The underlying method must be declared to receive one parameter for the received workflow
   * state changes.
   */
  @Target(ElementType.TYPE)
  @Retention(RetentionPolicy.RUNTIME)
  @Documented
  @interface FromWorkflow {
    /**
     * Assign the class type of the workflow one intends to consume from, which must extend {@link
     * akka.javasdk.workflow.Workflow}.
     */
    Class<? extends Workflow<?>> value();
  }

  /**
   * Annotation for consuming messages from a topic (i.e PubSub or Kafka topic).
   *
   * <p>The underlying method must be declared to receive one parameter for the received messages.
   * Use one method with the common message type as parameter, or several methods with different
   * parameter types corresponding to different messages types.
   */
  @Target(ElementType.TYPE)
  @Retention(RetentionPolicy.RUNTIME)
  @Documented
  @interface FromTopic {
    /** Assign the name of the topic to consume the stream from. */
    String value();

    /** Assign the consumer group name to be used on the broker. */
    String consumerGroup() default "";

    /**
     * This option is only available for classes. Using it in a method has no effect.
     *
     * <p>When there is no method in the class whose input type matches the event type:
     *
     * <ul>
     *   <li>if ignoreUnknown is true the event is discarded
     *   <li>if false, an Exception is raised
     * </ul>
     *
     * <p>Be aware that this class then also discards message types that the producer adds later,
     * before this class has a method for them, and never processes those messages.
     */
    boolean ignoreUnknown() default false;
  }

  /**
   * Annotation for consuming messages from another service.
   *
   * <p>The underlying method must be declared to receive one parameter for the received messages.
   * Use one method with the common event type as parameter, or several methods with different
   * parameter types corresponding to different message types.
   */
  @Target(ElementType.TYPE)
  @Retention(RetentionPolicy.RUNTIME)
  @Documented
  @interface FromServiceStream {

    /** The unique identifier of the stream in the producing service */
    String id();

    /**
     * The deployed name of the service to consume from, can be the deployed name of another service
     * in the same project or a fully qualified public hostname of a service in a different project.
     * Together with {@link #platformService()}, it is the bare name of a service in that platform
     * service.
     *
     * <p>Note: The service name is used as unique identifier for tracking progress when consuming
     * it. Changing this name will lead to starting over from the beginning of the event stream.
     *
     * <p>Can be a template referencing an environment variable "${MY_ENV_NAME}" set for the service
     * at deployment.
     */
    String service();

    /**
     * The platform service the producing service belongs to, when consuming from a service that is
     * part of a platform service enabled in this project rather than a service in the project
     * itself. Empty when the producing service is a service in this project.
     *
     * <p>When set, {@link #service()} must be a bare service name. Neither value can be a template.
     *
     * <p>Note: The platform service is part of the identifier for tracking progress. Setting or
     * changing it starts over from the beginning of the event stream.
     *
     * <p>In dev mode, the producing service is looked up by name only. In the test kit, a mocked
     * stream is registered by service name and stream id, and also applies to a service with that
     * name in a platform service. A deployment outside the Akka platform fails at start with this
     * setting.
     */
    String platformService() default "";

    /**
     * In case you need to consume the same stream multiple times, each subscription should have a
     * unique consumer group.
     *
     * <p>Changing the consumer group will lead to starting over from the beginning of the stream.
     */
    String consumerGroup() default "";

    /**
     * When there is no method in the class whose input type matches the event type:
     *
     * <ul>
     *   <li>if ignoreUnknown is true the event is discarded
     *   <li>if false, an Exception is raised
     * </ul>
     *
     * <p>Be aware that this class then also discards message types that the producer adds later,
     * before this class has a method for them, and never processes those messages.
     */
    boolean ignoreUnknown() default false;
  }

  /**
   * Annotation for a {@link akka.javasdk.consumer.Consumer} that consumes the records of the ledger
   * of its own service.
   *
   * <p>The parameter types of the handler methods select the kinds of records that the consumer
   * receives. A handler for {@link akka.javasdk.ledger.FlowRecord} selects all record types. These
   * are {@link akka.javasdk.ledger.InteractionRecord}, {@link akka.javasdk.ledger.ActivityRecord},
   * {@link akka.javasdk.ledger.GuardrailDecisionRecord}, {@link
   * akka.javasdk.ledger.EvaluationRecord} and {@link akka.javasdk.ledger.ClassificationRecord}.
   *
   * <p>The metadata of a record carries these CloudEvent attributes:
   *
   * <ul>
   *   <li>{@code ce-id} holds the record id.
   *   <li>{@code ce-subject} holds the flow id. It is absent for a record outside a flow. {@code
   *       messageContext().eventSubject()} returns it.
   *   <li>{@code ce-source} names the producer of the record as a percent-encoded URI reference.
   *       For an interaction or an activity, it is the component id of the agent. For a guardrail
   *       decision, it is the guardrail name. For an evaluation, it is the component id of the
   *       evaluator. For a classification, it is the classifier name.
   * </ul>
   *
   * <p>The ledger consumer has these delivery guarantees:
   *
   * <ul>
   *   <li>Delivery is at least once.
   *   <li>The records of one flow arrive in the order they happened. Records outside a flow have no
   *       order guarantee.
   *   <li>A guardrail decision or an activity record can arrive before its interaction. The runtime
   *       writes an interaction when it ends.
   *   <li>The consumer receives only the records of its own service.
   *   <li>In a multi-region service, the consumer in every region receives the records of every
   *       region. {@code messageContext().originRegion()} names the region that wrote the record.
   *   <li>A new consumer receives all records that the ledger still holds. {@link StartFrom} can
   *       set a later start. Records that retention dropped do not arrive.
   *   <li>A handler added later receives only the records after the current offset. The consumer
   *       does not receive the earlier records of its kind.
   *   <li>The consumer skips a record that this version of the SDK does not know, such as an
   *       evaluation of a new kind of subject. An SDK upgrade does not deliver the skipped records
   *       again.
   *   <li>The consumer receives allow decisions of guardrails, unless the service turns off allow
   *       records.
   *   <li>The consumer receives no records when {@code akka.javasdk.agent.ledger.enabled} is {@code
   *       false}.
   * </ul>
   */
  @Target(ElementType.TYPE)
  @Retention(RetentionPolicy.RUNTIME)
  @Documented
  @interface FromLedger {}

  /**
   * Where a {@link akka.javasdk.consumer.Consumer} starts when it is deployed for the first time.
   *
   * <p>Without this annotation a new consumer processes the whole history of its source. With
   * {@code latest} it starts from the time of its first deployment, with {@code timestamp} it
   * starts from the given point in time. Exactly one of the two must be set. Events and state
   * changes from before the start point are not consumed.
   *
   * <p>Supported for consumers of Event Sourced Entities, Key Value Entities, Workflows, service to
   * service event streams, message broker topics and the ledger. For a topic, the start point is
   * compared with the time of each message. Apache Kafka, Azure Event Hubs and Google Cloud Pub/Sub
   * differ in which messages they can still deliver, see the documentation of the broker. A
   * consumer of an Azure Event Hubs topic must set a {@link FromTopic#consumerGroup() consumer
   * group}.
   *
   * <p>The start point is recorded on the first deployment and is permanent. The service refuses to
   * start if it is removed or changed, except that a timestamp can change to {@code latest}. To
   * start over from a different point, give the consumer a new component id.
   *
   * <p>See the "Consuming and producing" page of the Akka SDK documentation for details, including
   * the behavior in development mode and in tests.
   */
  @Target(ElementType.TYPE)
  @Retention(RetentionPolicy.RUNTIME)
  @Documented
  @interface StartFrom {

    /** Start from the time of the first deployment of the consumer. */
    boolean latest() default false;

    /** Start from a point in time, an ISO-8601 instant such as {@code "2026-10-01T00:00:00Z"}. */
    String timestamp() default "";
  }
}
