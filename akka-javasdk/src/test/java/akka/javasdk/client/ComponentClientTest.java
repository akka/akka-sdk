/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import akka.NotUsed;
import akka.javasdk.Metadata;
import akka.javasdk.evaluation.EvaluationContext;
import akka.javasdk.evaluation.Evaluator;
import akka.javasdk.impl.*;
import akka.javasdk.impl.client.ComponentClientImpl;
import akka.javasdk.impl.client.DeferredCallImpl;
import akka.javasdk.impl.serialization.Serializer;
import akka.javasdk.testmodels.Number;
import akka.javasdk.testmodels.action.ActionsTestModels.ActionWithOneParam;
import akka.javasdk.testmodels.action.ActionsTestModels.ActionWithoutParam;
import akka.javasdk.testmodels.keyvalueentity.Counter;
import akka.javasdk.testmodels.keyvalueentity.User;
import akka.javasdk.testmodels.view.ViewTestModels;
import akka.javasdk.testmodels.view.ViewTestModels.UserByEmailWithGet;
import akka.runtime.sdk.spi.*;
import akka.runtime.sdk.spi.AgentClient;
import akka.runtime.sdk.spi.AutonomousAgentClient;
import akka.runtime.sdk.spi.TimedActionClient;
import akka.runtime.sdk.spi.ViewClient;
import akka.runtime.sdk.spi.WorkflowClient;
import com.google.protobuf.InvalidProtocolBufferException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import scala.Option;
import scala.concurrent.ExecutionContext;

class ComponentClientTest {

  private final Serializer serializer = new Serializer();
  private ComponentClientImpl componentClient;

  @BeforeEach
  public void initEach() {
    // FIXME what are we actually testing here?
    var dummyComponentClients =
        new ComponentClients() {
          @Override
          public EntityClient eventSourcedEntityClient() {
            return null;
          }

          @Override
          public EntityClient keyValueEntityClient() {
            return null;
          }

          @Override
          @Deprecated
          public EntityClient workFlowClient() {
            return null;
          }

          @Override
          public WorkflowClient workflowClient() {
            return null;
          }

          @Override
          public TimerClient timerClient() {
            return null;
          }

          @Override
          public AgentClient agentClient() {
            return null;
          }

          @Override
          public ViewClient viewClient() {
            return null;
          }

          @Override
          public TimedActionClient timedActionClient() {
            return null;
          }

          @Override
          public AutonomousAgentClient autonomousAgentClient() {
            return null;
          }

          @Override
          public SpiObjectStorage objectStorage() {
            return null;
          }

          @Override
          public SpiDecisionModelClient decisionModelClient() {
            return null;
          }
        };
    componentClient =
        new ComponentClientImpl(
            dummyComponentClients,
            null,
            serializer,
            null,
            Option.empty(),
            Option.empty(),
            ExecutionContext.global(),
            null);
  }

  @Test
  public void shouldReturnDeferredCallForCallWithNoParameter() {
    // given
    // when
    DeferredCallImpl<NotUsed, Object> call =
        (DeferredCallImpl<NotUsed, Object>)
            componentClient.forTimedAction().method(ActionWithoutParam::message).deferred();

    // then
    assertEquals(call.componentType(), TimedActionType$.MODULE$);
  }

  @Test
  public void shouldReturnDeferredCallForCallWithOneParameter() {
    // given
    // when
    DeferredCallImpl<String, Object> call =
        (DeferredCallImpl<String, Object>)
            componentClient
                .forTimedAction()
                .method(ActionWithOneParam::message)
                .deferred("Message");

    // then
    assertEquals("Message", call.message());
  }

  @Test
  public void shouldReturnDeferredCallWithTraceParent() {
    // given
    String traceparent = "074c4c8d-d87c-4573-847f-77951ce4e0a4";
    Metadata metadata = MetadataImpl.Empty().set("traceparent", traceparent);
    // when
    DeferredCallImpl<NotUsed, Object> call =
        (DeferredCallImpl<NotUsed, Object>)
            componentClient
                .forTimedAction()
                .method(ActionWithoutParam::message)
                .withMetadata(metadata)
                .deferred();

    // then
    assertThat(call.metadata().get("traceparent").get()).isEqualTo(traceparent);
  }

  @Test
  public void shouldReturnDeferredCallForValueEntity() throws InvalidProtocolBufferException {
    // given
    Integer param = 10;
    var id = "abc123";

    // when
    DeferredCallImpl<Integer, Number> call =
        (DeferredCallImpl<Integer, Number>)
            componentClient.forKeyValueEntity(id).method(Counter::randomIncrease).deferred(param);

    // then
    assertThat(call.componentId())
        .isEqualTo(ComponentDescriptorFactory.readComponentIdValue(Counter.class));
    assertEquals(10, call.message());
  }

  @Test
  public void shouldReturnNonDeferrableCallForViewRequest() {
    // given
    String email = "email@example.com";

    ViewTestModels.ByEmail body = new ViewTestModels.ByEmail(email);
    // when
    ComponentInvokeOnlyMethodRef1<ViewTestModels.ByEmail, User> call =
        componentClient.forView().method(UserByEmailWithGet::getUser);

    // not much to assert here
  }

  @Test
  public void shouldRejectAClassThatIsNotAnEvaluatorWithAComponentId() {
    assertThrows(NullPointerException.class, () -> componentClient.forEvaluator(null));
    assertThrows(IllegalArgumentException.class, () -> componentClient.forEvaluator(Counter.class));
    assertThrows(
        IllegalArgumentException.class,
        () -> componentClient.forEvaluator(EvaluatorWithoutComponentId.class));
  }

  static class EvaluatorWithoutComponentId extends Evaluator {
    @Override
    public Effect evaluate(EvaluationContext context) {
      return effects().notApplicable("never started");
    }
  }
}
