/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk;

import static java.time.temporal.ChronoUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

import akka.Done;
import akka.actor.testkit.typed.javadsl.LoggingTestKit;
import akka.javasdk.CommandException;
import akka.javasdk.Metadata;
import akka.javasdk.client.EventSourcedEntityClient;
import akka.javasdk.testkit.TestKit;
import akka.javasdk.testkit.TestKitSupport;
import akkajavasdk.components.MyException;
import akkajavasdk.components.eventsourcedentities.FilterAndTtlEsEntity;
import akkajavasdk.components.eventsourcedentities.counter.Counter;
import akkajavasdk.components.eventsourcedentities.counter.CounterCommand;
import akkajavasdk.components.eventsourcedentities.counter.CounterEntity;
import akkajavasdk.components.eventsourcedentities.hierarchy.AbstractTextConsumer;
import akkajavasdk.components.eventsourcedentities.hierarchy.TextEsEntity;
import com.typesafe.config.ConfigFactory;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(Junit5LogCapturing.class)
public class EventSourcedEntityTest extends TestKitSupport {

  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT.withAdditionalConfig(
        ConfigFactory.parseString(
            """
            akka.javasdk.event-sourced-entity.snapshot-every = 10
            """));
  }

  @Test
  public void verifyCounterEventSourcedWiring() {
    var counterId = "hello";
    var client = componentClient.forEventSourcedEntity(counterId);

    Integer counterIncrease = increaseCounter(client, 10);
    assertEquals(10, counterIncrease);

    Integer counterMultiply = multiplyCounter(client, 20);
    assertEquals(200, counterMultiply);

    int counterGet = getCounter(client);
    assertEquals(200, counterGet);
  }

  @Test
  public void verifyEventMetadata() {
    var counterId = "hello-meta";
    var client = componentClient.forEventSourcedEntity(counterId);

    var metadata = Metadata.EMPTY.add(CounterEntity.META_KEY, "test-value").add("other", "blah");
    Integer counterIncrease =
        client.method(CounterEntity::increase).withMetadata(metadata).invoke(10);

    assertEquals(10, counterIncrease);

    Counter counterState = client.method(CounterEntity::getState).invoke();
    assertEquals(10, counterState.value());
    assertEquals("test-value", counterState.meta());

    restartCounterEntity(client);

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .until(
            () -> client.method(CounterEntity::getState).invoke().meta(),
            new IsEqual("test-value"));
  }

  @Test
  public void verifyEventSourcedEntityRunsOnVirtualThread() {
    var result =
        componentClient
            .forEventSourcedEntity("hello")
            .method(CounterEntity::commandHandlerIsOnVirtualThread)
            .invoke();
    assertThat(result).isTrue();
  }

  @Test
  public void verifyCounterEventSourcedDeletion() {
    var counterId = "deleted-hello";
    var client = componentClient.forEventSourcedEntity(counterId);

    var isDeleted = client.method(CounterEntity::getDeleted).invoke();
    assertThat(isDeleted).isFalse();

    client.method(CounterEntity::delete).invoke();

    var isDeleted2 = client.method(CounterEntity::getDeleted).invoke();
    assertThat(isDeleted2).isTrue();
  }

  @Test
  public void verifyCounterErrorEffect() {
    var counterId = "hello-error";
    var client = componentClient.forEventSourcedEntity(counterId);
    assertThrows(IllegalArgumentException.class, () -> increaseCounterWithError(client, -1));
  }

  @Test
  public void verifyCounterResultResponse() {

    var client = componentClient.forEventSourcedEntity("testing");

    Result<CounterEntity.Error, Counter> result =
        await(client.method(CounterEntity::increaseWithResult).invokeAsync(-10));

    assertThat(result.error()).isEqualTo(CounterEntity.Error.TOO_LOW);

    Result<CounterEntity.Error, Counter> result2 =
        await(client.method(CounterEntity::increaseWithResult).invokeAsync(1000001));

    assertThat(result2.error()).isEqualTo(CounterEntity.Error.TOO_HIGH);

    Result<CounterEntity.Error, Counter> result3 =
        await(client.method(CounterEntity::increaseWithResult).invokeAsync(123));

    assertThat(result3.success()).isEqualTo(new Counter(123));
  }

  @Test
  public void verifyCounterGenericCommand() {

    var client = componentClient.forEventSourcedEntity("testing-generics");

    Integer result1 =
        await(client.method(CounterEntity::multiIncrease).invokeAsync(List.of(1, 5, 7)));

    assertThat(result1).isEqualTo(13);

    Integer result2 =
        await(
            client
                .method(CounterEntity::multiIncreaseCommands)
                .invokeAsync(
                    List.of(new CounterEntity.DoIncrease(1), new CounterEntity.DoIncrease(5))));

    assertThat(result2).isEqualTo(19);
  }

  @Test
  public void verifyCounterEventSourcedAfterRestart() {

    var counterId = "helloRestart";
    var client = componentClient.forEventSourcedEntity(counterId);

    increaseCounter(client, 15);
    multiplyCounter(client, 2);
    int counterGet = getCounter(client);
    assertEquals(30, counterGet);

    // force restart of counter entity
    restartCounterEntity(client);

    // events should be replayed successfully and
    // counter value should be the same as previously
    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.SECONDS)
        .until(() -> getCounter(client), new IsEqual(30));
  }

  @Test
  public void verifyCounterEventSourcedAfterRestartFromSnapshot() {

    // snapshotting with akka.javasdk.event-sourced-entity.snapshot-every = 10
    var counterId = "restartFromSnapshot";
    var client = componentClient.forEventSourcedEntity(counterId);

    // force the entity to snapshot
    for (int i = 0; i < 10; i++) {
      increaseCounter(client, 1);
    }
    assertEquals(10, getCounter(client));

    // force restart of counter entity
    restartCounterEntity(client);

    // current state is based on snapshot and should be the same as previously
    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .until(() -> getCounter(client), new IsEqual(10));
  }

  @Test
  public void verifyRequestWithSealedCommand() {
    var client = componentClient.forEventSourcedEntity("counter-with-sealed-command-handler");
    await(client.method(CounterEntity::handle).invokeAsync(new CounterCommand.Set(123)));

    Integer result1 = client.method(CounterEntity::get).invoke();
    assertThat(result1).isEqualTo(123);

    await(client.method(CounterEntity::handle).invokeAsync(new CounterCommand.Increase(123)));

    Integer result2 = client.method(CounterEntity::get).invoke();
    assertThat(result2).isEqualTo(246);
  }

  @Test
  public void verifyRequestWithDefaultProtoValuesWithEntity() {
    var client = componentClient.forEventSourcedEntity("some-counter");
    increaseCounter(client, 2);
    Integer result = client.method(CounterEntity::set).invoke(0);
    assertThat(result).isEqualTo(0);
  }

  @Test
  public void testHierarchyEntity() {
    var client = componentClient.forEventSourcedEntity("some-id");

    client.method(TextEsEntity::setText).invoke("my text");

    var result = client.method(TextEsEntity::getText).invoke();
    assertThat(result).isEqualTo(Optional.of("my text"));

    // also verify that hierarchy consumer works
    Awaitility.await()
        .untilAsserted(
            () ->
                assertThat(StaticTestBuffer.getValue(AbstractTextConsumer.BUFFER_KEY))
                    .isEqualTo("my text"));
  }

  @Test
  public void shouldTestExceptions() {
    var exc1 =
        Assertions.assertThrows(
            CommandException.class,
            () -> {
              componentClient
                  .forEventSourcedEntity("1")
                  .method(CounterEntity::run)
                  .invoke("errorMessage");
            });
    assertThat(exc1.getMessage()).isEqualTo("errorMessage");

    var exc2 =
        Assertions.assertThrows(
            CommandException.class,
            () -> {
              componentClient
                  .forEventSourcedEntity("1")
                  .method(CounterEntity::run)
                  .invoke("errorCommandException");
            });
    assertThat(exc2.getMessage()).isEqualTo("errorCommandException");

    var exc3 =
        Assertions.assertThrows(
            MyException.class,
            () -> {
              componentClient
                  .forEventSourcedEntity("1")
                  .method(CounterEntity::run)
                  .invoke("errorMyException");
            });
    assertThat(exc3.getMessage()).isEqualTo("errorMyException");
    assertThat(exc3.getData()).isEqualTo(new MyException.SomeData("some data"));

    var exc4 =
        Assertions.assertThrows(
            MyException.class,
            () -> {
              componentClient
                  .forEventSourcedEntity("1")
                  .method(CounterEntity::run)
                  .invoke("throwMyException");
            });
    assertThat(exc4.getMessage()).isEqualTo("throwMyException");
    assertThat(exc4.getData()).isEqualTo(new MyException.SomeData("some data"));

    var exc5 =
        Assertions.assertThrows(
            RuntimeException.class,
            () -> {
              componentClient
                  .forEventSourcedEntity("1")
                  .method(CounterEntity::run)
                  .invoke("throwRuntimeException");
            });
    assertThat(exc5.getMessage())
        .contains("Unexpected failure: java.lang.RuntimeException: throwRuntimeException");
  }

  // not really specific to ES but to cover component client serializing BigDecimal
  @Test
  public void componentClientShouldPassBigDecimalFine() {
    var client = componentClient.forEventSourcedEntity("some-counter");
    var someBigDecimal = new BigDecimal("12345678901234567890.12345678901234567890");
    var nonWrapped = client.method(CounterEntity::passBigDecimalThrough).invoke(someBigDecimal);
    assertThat(nonWrapped).isEqualTo(someBigDecimal);

    var wrapped =
        client
            .method(CounterEntity::passWrappedBigDecimalThrough)
            .invoke(new CounterEntity.WrappedBigDecimal(someBigDecimal));
    assertThat(wrapped.value()).isEqualTo(someBigDecimal);
  }

  // The sequence number counts the event that the runtime stores for a filter change.
  @Test
  public void verifyReplicationFilterChangeWithoutEvents() {
    var client = componentClient.forEventSourcedEntity("filter-change-without-events");
    client.method(FilterAndTtlEsEntity::setValue).invoke("a");
    long afterValue = client.method(FilterAndTtlEsEntity::sequenceNumber).invoke();

    client.method(FilterAndTtlEsEntity::replicateTo).invoke("region-a");
    long afterFilter = client.method(FilterAndTtlEsEntity::sequenceNumber).invoke();
    assertThat(afterFilter).isGreaterThan(afterValue);

    client.method(FilterAndTtlEsEntity::persistNoEventsAndReplicateTo).invoke("region-b");
    long afterSecondFilter = client.method(FilterAndTtlEsEntity::sequenceNumber).invoke();
    assertThat(afterSecondFilter).isGreaterThan(afterFilter);
  }

  @Test
  public void verifyReplicationFilterChangeWithoutStateFails() {
    var exc1 =
        assertThrows(
            RuntimeException.class,
            () ->
                componentClient
                    .forEventSourcedEntity("filter-change-without-state-1")
                    .method(FilterAndTtlEsEntity::replicateTo)
                    .invoke("region-a"));
    assertThat(exc1.getMessage()).contains(FILTER_CHANGE_WITHOUT_STATE_MESSAGE);

    var exc2 =
        assertThrows(
            RuntimeException.class,
            () ->
                componentClient
                    .forEventSourcedEntity("filter-change-without-state-2")
                    .method(FilterAndTtlEsEntity::persistNoEventsAndReplicateTo)
                    .invoke("region-a"));
    assertThat(exc2.getMessage()).contains(FILTER_CHANGE_WITHOUT_STATE_MESSAGE);
  }

  // A filter with no regions changes nothing, so it stays a reply, also when the state is null.
  @Test
  public void verifyEmptyReplicationFilterWithoutEventsIsReply() {
    var client = componentClient.forEventSourcedEntity("empty-filter-without-events");
    assertThat(client.method(FilterAndTtlEsEntity::replicateToNoRegions).invoke())
        .isEqualTo(Done.getInstance());
    assertThat(client.method(FilterAndTtlEsEntity::sequenceNumber).invoke()).isEqualTo(0L);
  }

  @Test
  public void verifyExpireAfterWithoutEventFails() {
    var client1 = componentClient.forEventSourcedEntity("expire-after-without-event-1");
    client1.method(FilterAndTtlEsEntity::setValue).invoke("a");
    var exc1 =
        assertThrows(
            RuntimeException.class,
            () -> client1.method(FilterAndTtlEsEntity::persistNoEventsWithExpiry).invoke());
    assertThat(exc1.getMessage()).contains(EXPIRE_AFTER_WITHOUT_EVENT_MESSAGE);

    var client2 = componentClient.forEventSourcedEntity("expire-after-without-event-2");
    client2.method(FilterAndTtlEsEntity::setValue).invoke("a");
    var exc2 =
        assertThrows(
            RuntimeException.class,
            () -> client2.method(FilterAndTtlEsEntity::replicateToWithExpiry).invoke("region-a"));
    assertThat(exc2.getMessage()).contains(EXPIRE_AFTER_WITHOUT_EVENT_MESSAGE);

    var client3 = componentClient.forEventSourcedEntity("expire-after-without-event-3");
    assertThat(client3.method(FilterAndTtlEsEntity::setValueWithExpiry).invoke("a"))
        .isEqualTo(Done.getInstance());
  }

  @Test
  public void verifyReplicationFilterChangeOnDeletedEntityFails() {
    var client = componentClient.forEventSourcedEntity("filter-change-on-deleted-entity");
    client.method(FilterAndTtlEsEntity::setValueAndDelete).invoke("a");

    // the runtime rejects the write, and the client gets an unexpected error without the reason
    LoggingTestKit.error("AK-00305")
        .expect(
            testKit.getActorSystem(),
            () ->
                assertThrows(
                    RuntimeException.class,
                    () -> client.method(FilterAndTtlEsEntity::replicateTo).invoke("region-a")));
  }

  @Test
  public void verifyExpireAfterWithDeleteFails() {
    var exc1 =
        assertThrows(
            RuntimeException.class,
            () ->
                componentClient
                    .forEventSourcedEntity("expire-after-with-delete-1")
                    .method(FilterAndTtlEsEntity::setValueAndDeleteWithExpiry)
                    .invoke("a"));
    assertThat(exc1.getMessage()).contains(EXPIRE_AFTER_WITH_DELETE_MESSAGE);

    var exc2 =
        assertThrows(
            RuntimeException.class,
            () ->
                componentClient
                    .forEventSourcedEntity("expire-after-with-delete-2")
                    .method(FilterAndTtlEsEntity::setValueWithExpiryAndDelete)
                    .invoke("a"));
    assertThat(exc2.getMessage()).contains(EXPIRE_AFTER_WITH_DELETE_MESSAGE);
  }

  private static final String EXPIRE_AFTER_WITHOUT_EVENT_MESSAGE =
      "expireAfter requires at least one persisted event in the same effect";

  private static final String EXPIRE_AFTER_WITH_DELETE_MESSAGE =
      "expireAfter cannot be combined with deleteEntity in the same effect";

  private static final String FILTER_CHANGE_WITHOUT_STATE_MESSAGE =
      "The state of the entity is null, so the replication filter cannot be changed without"
          + " persisting an event. Persist an event with the filter change, or return a state from"
          + " emptyState().";

  private Integer increaseCounter(EventSourcedEntityClient client, int value) {
    return client.method(CounterEntity::increase).invoke(value);
  }

  private Counter increaseCounterWithError(EventSourcedEntityClient client, int value) {
    return client.method(CounterEntity::increaseWithError).invoke(value);
  }

  private Integer multiplyCounter(EventSourcedEntityClient client, int value) {
    return client.method(CounterEntity::times).invoke(value);
  }

  private void restartCounterEntity(EventSourcedEntityClient client) {
    try {
      client.method(CounterEntity::restart).invoke();
      fail("This should not be reached");
    } catch (Exception ignored) {
    }
  }

  private Integer getCounter(EventSourcedEntityClient client) {
    return client.method(CounterEntity::get).invoke();
  }
}
