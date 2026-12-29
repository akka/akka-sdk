/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk;

import static akka.Done.done;
import static akkajavasdk.components.workflowentities.TransferConsumer.TRANSFER_CONSUMER_STORE;
import static java.time.temporal.ChronoUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import akka.Done;
import akka.actor.testkit.typed.LoggingEvent;
import akka.actor.testkit.typed.javadsl.LoggingTestKit;
import akka.javasdk.CommandException;
import akka.javasdk.testkit.TestKitSupport;
import akkajavasdk.components.MyException;
import akkajavasdk.components.actions.echo.Message;
import akkajavasdk.components.views.TransferView;
import akkajavasdk.components.workflowentities.DummyTransferStore;
import akkajavasdk.components.workflowentities.DummyWorkflow;
import akkajavasdk.components.workflowentities.FailingCounterEntity;
import akkajavasdk.components.workflowentities.Transfer;
import akkajavasdk.components.workflowentities.TransferState;
import akkajavasdk.components.workflowentities.TransferWorkflow;
import akkajavasdk.components.workflowentities.TransferWorkflow.TransferNotification.DepositCompleted;
import akkajavasdk.components.workflowentities.TransferWorkflow.TransferNotification.WithdrawCompleted;
import akkajavasdk.components.workflowentities.TransferWorkflowWithFraudDetection;
import akkajavasdk.components.workflowentities.WalletEntity;
import akkajavasdk.components.workflowentities.WorkflowCallingOtherWorkflowCommandHandler;
import akkajavasdk.components.workflowentities.WorkflowCallingOtherWorkflowStep;
import akkajavasdk.components.workflowentities.WorkflowSettingCallingOtherWorkflowStep;
import akkajavasdk.components.workflowentities.WorkflowTimeoutSettingCallingOtherWorkflowStep;
import akkajavasdk.components.workflowentities.WorkflowWithDefaultRecoverStrategy;
import akkajavasdk.components.workflowentities.WorkflowWithPauseTimeout;
import akkajavasdk.components.workflowentities.WorkflowWithPausedStateUpdate;
import akkajavasdk.components.workflowentities.WorkflowWithRecoverStrategy;
import akkajavasdk.components.workflowentities.WorkflowWithStepTimeout;
import akkajavasdk.components.workflowentities.WorkflowWithTimeout;
import akkajavasdk.components.workflowentities.WorkflowWithTimer;
import akkajavasdk.components.workflowentities.WorkflowWithoutInitialState;
import akkajavasdk.components.workflowentities.hierarchy.TextWorkflow;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import kalix.runtime.CorrelatedRuntimeException;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(Junit5LogCapturing.class)
public class WorkflowTest extends TestKitSupport {

  @Test
  public void shouldTerminateNotStartedWorkflow() {
    var workflowId = randomId();

    Done done = componentClient.forWorkflow(workflowId).terminate(DummyWorkflow.class);
    assertThat(done).isEqualTo(done());

    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> componentClient.forWorkflow(workflowId).method(DummyWorkflow::update).invoke())
        .withMessageContaining("Transition not allowed");
  }

  @Test
  public void shouldTerminateAsync() throws Exception {
    var workflowId = randomId();

    componentClient.forWorkflow(workflowId).method(DummyWorkflow::update).invoke();
    Done done =
        componentClient
            .forWorkflow(workflowId)
            .terminateAsync(DummyWorkflow.class)
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
    assertThat(done).isEqualTo(done());
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                componentClient
                    .forWorkflow(workflowId)
                    .method(DummyWorkflow::incrementAndPause)
                    .invoke(10))
        .withMessageContaining("Transition not allowed");
  }

  @Test
  public void shouldTerminateCompletedWorkflowIdempotently() {
    var workflowId = randomId();

    String started =
        componentClient.forWorkflow(workflowId).method(DummyWorkflow::startAndFinish).invoke();
    assertThat(started).isEqualTo("ok");

    assertThat(componentClient.forWorkflow(workflowId).terminate(DummyWorkflow.class))
        .isEqualTo(done());
    // Idempotent — a second terminate is a no-op that still replies OK.
    assertThat(componentClient.forWorkflow(workflowId).terminate(DummyWorkflow.class))
        .isEqualTo(done());
  }

  @Test
  public void shouldRecordTerminationReason() {
    var workflowId = randomId();

    Done done =
        LoggingTestKit.info("workflow terminated, reason [because]")
            .expect(
                testKit.getActorSystem(),
                () ->
                    componentClient
                        .forWorkflow(workflowId)
                        .terminate(DummyWorkflow.class, "because"));
    assertThat(done).isEqualTo(done());
  }

  @Test
  public void shouldTreatEmptyReasonAsNone() {
    var workflowId = randomId();

    Done done =
        LoggingTestKit.info("workflow terminated, reason [<none>]")
            .expect(
                testKit.getActorSystem(),
                () -> componentClient.forWorkflow(workflowId).terminate(DummyWorkflow.class));
    assertThat(done).isEqualTo(done());
  }

  @Test
  public void shouldPreserveFirstReasonOnIdempotentReterminate() {
    var workflowId = randomId();

    // First terminate records "first".
    LoggingTestKit.info("workflow terminated, reason [first]")
        .expect(
            testKit.getActorSystem(),
            () -> componentClient.forWorkflow(workflowId).terminate(DummyWorkflow.class, "first"));

    // Second terminate is a no-op against an already-terminated workflow:
    // the runtime emits "already finished [Terminated], ignoring terminate" at DEBUG and
    // does NOT emit another "workflow terminated, reason [...]" line. We assert the
    // ignoring-log appears (i.e. the second reason was discarded by the runtime).
    LoggingTestKit.debug("already finished [Terminated], ignoring terminate")
        .expect(
            testKit.getActorSystem(),
            () -> componentClient.forWorkflow(workflowId).terminate(DummyWorkflow.class, "second"));
  }

  @Test
  public void shouldSuspendAndResumePausedWorkflow() {
    var workflowId = randomId();

    // Move workflow into Paused via the pause step.
    componentClient.forWorkflow(workflowId).method(DummyWorkflow::update).invoke();

    Done suspended = componentClient.forWorkflow(workflowId).suspend(DummyWorkflow.class);
    assertThat(suspended).isEqualTo(done());

    Done resumed = componentClient.forWorkflow(workflowId).resume(DummyWorkflow.class);
    assertThat(resumed).isEqualTo(done());

    // Workflow is back to its paused state and still accepts further commands.
    Integer state = componentClient.forWorkflow(workflowId).method(DummyWorkflow::get).invoke();
    assertThat(state).isEqualTo(20);
  }

  @Test
  public void shouldSuspendAndResumeAsync() throws Exception {
    var workflowId = randomId();

    componentClient.forWorkflow(workflowId).method(DummyWorkflow::update).invoke();

    Done suspended =
        componentClient
            .forWorkflow(workflowId)
            .suspendAsync(DummyWorkflow.class)
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
    assertThat(suspended).isEqualTo(done());

    Done resumed =
        componentClient
            .forWorkflow(workflowId)
            .resumeAsync(DummyWorkflow.class)
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
    assertThat(resumed).isEqualTo(done());
  }

  @Test
  public void shouldSuspendIdempotently() {
    var workflowId = randomId();

    componentClient.forWorkflow(workflowId).method(DummyWorkflow::update).invoke();

    assertThat(componentClient.forWorkflow(workflowId).suspend(DummyWorkflow.class))
        .isEqualTo(done());
    // Second suspend is a no-op against an already-suspended workflow.
    LoggingTestKit.debug("already suspended, ignoring suspend")
        .expect(
            testKit.getActorSystem(),
            () -> componentClient.forWorkflow(workflowId).suspend(DummyWorkflow.class));
  }

  @Test
  public void shouldRecordSuspendReason() {
    var workflowId = randomId();

    componentClient.forWorkflow(workflowId).method(DummyWorkflow::update).invoke();

    Done done =
        LoggingTestKit.info("workflow suspended, reason [maintenance]")
            .expect(
                testKit.getActorSystem(),
                () ->
                    componentClient
                        .forWorkflow(workflowId)
                        .suspend(DummyWorkflow.class, "maintenance"));
    assertThat(done).isEqualTo(done());
  }

  @Test
  public void shouldTreatEmptySuspendReasonAsNone() {
    var workflowId = randomId();

    componentClient.forWorkflow(workflowId).method(DummyWorkflow::update).invoke();

    Done done =
        LoggingTestKit.info("workflow suspended, reason [<none>]")
            .expect(
                testKit.getActorSystem(),
                () -> componentClient.forWorkflow(workflowId).suspend(DummyWorkflow.class));
    assertThat(done).isEqualTo(done());
  }

  @Test
  public void shouldIgnoreResumeOnNonSuspendedWorkflow() {
    var workflowId = randomId();

    // update() schedules the pause step but returns before it has run, so the workflow
    // may still be Executing when invoke() returns. Wait for the runtime's pause log to
    // confirm the status is actually Paused before exercising resume.
    LoggingTestKit.debug("paused, cancelling ticker and passivating")
        .expect(
            testKit.getActorSystem(),
            () -> componentClient.forWorkflow(workflowId).method(DummyWorkflow::update).invoke());

    // Workflow is Paused, not Suspended — resume is a successful no-op.
    LoggingTestKit.debug("not suspended (status [Paused]), ignoring resume")
        .expect(
            testKit.getActorSystem(),
            () ->
                assertThat(componentClient.forWorkflow(workflowId).resume(DummyWorkflow.class))
                    .isEqualTo(done()));
  }

  @Test
  public void shouldNotStartTransferForWithNegativeAmount() {
    var walletId1 = randomId();
    var walletId2 = randomId();
    createWallet(walletId1, 100);
    createWallet(walletId2, 100);
    var transferId = randomTransferId();
    var transfer = new Transfer(walletId1, walletId2, -10);

    Message message =
        componentClient
            .forWorkflow(transferId)
            .method(TransferWorkflow::startTransfer)
            .invoke(transfer);

    assertThat(message.text()).isEqualTo("Transfer amount should be greater than zero");
  }

  @Test
  public void shouldTransferMoneyAndDelete() {
    var walletId1 = randomId();
    var walletId2 = randomId();
    createWallet(walletId1, 100);
    createWallet(walletId2, 100);
    var transferId = randomTransferId();
    var transfer = new Transfer(walletId1, walletId2, 10);

    Message response =
        componentClient
            .forWorkflow(transferId)
            .method(TransferWorkflow::startTransfer)
            .invoke(transfer);

    assertThat(response.text()).contains("transfer started");

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var balance1 = getWalletBalance(walletId1);
              var balance2 = getWalletBalance(walletId2);

              assertThat(balance1).isEqualTo(90);
              assertThat(balance2).isEqualTo(110);
            });

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              // this is mostly to verify that the last step (Runnable + Supplier) worked as expect
              String lastStep =
                  componentClient
                      .forWorkflow(transferId)
                      .method(TransferWorkflow::getLastStep)
                      .invoke()
                      .text();
              assertThat(lastStep).isEqualTo("logAndStop");
            });

    Awaitility.await()
        .ignoreExceptions()
        .atMost(5, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              List<String> workflowSteps =
                  telemetryReader.getWorkflowSteps(TransferWorkflow.class, transferId);
              assertThat(workflowSteps).containsOnly("withdraw-step", "deposit-step", "logAndStop");
            });

    var isDeleted =
        componentClient.forWorkflow(transferId).method(TransferWorkflow::hasBeenDeleted).invoke();
    assertThat(isDeleted).isFalse();

    componentClient.forWorkflow(transferId).method(TransferWorkflow::delete).invoke();

    var isDeletedAfterDeletion =
        componentClient.forWorkflow(transferId).method(TransferWorkflow::hasBeenDeleted).invoke();
    assertThat(isDeletedAfterDeletion).isTrue();
  }

  @Test
  public void shouldNotifyAboutTheProgress() {
    var walletId1 = randomId();
    var walletId2 = randomId();
    createWallet(walletId1, 100);
    createWallet(walletId2, 100);
    var transferId = randomTransferId();
    var transfer = new Transfer(walletId1, walletId2, 10);

    var notifications = new ArrayList<TransferWorkflow.TransferNotification>();

    componentClient
        .forWorkflow(transferId)
        .notificationStream(TransferWorkflow::updates)
        .source()
        .runForeach(notifications::add, testKit.getMaterializer());

    Message response =
        componentClient
            .forWorkflow(transferId)
            .method(TransferWorkflow::startTransfer)
            .invoke(transfer);

    assertThat(response.text()).contains("transfer started");

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              assertThat(notifications)
                  .containsOnly(
                      new WithdrawCompleted(transfer.from(), transfer.amount()),
                      new DepositCompleted(transfer.to(), transfer.amount()));
            });
  }

  @Test
  public void shouldUpdateAndDelete() {
    var walletId1 = randomId();
    var walletId2 = randomId();
    var transferId = randomTransferId();
    var transfer = new Transfer(walletId1, walletId2, 10);

    componentClient
        .forWorkflow(transferId)
        .method(TransferWorkflow::updateAndDelete)
        .invoke(transfer);

    var isDeleted =
        componentClient.forWorkflow(transferId).method(TransferWorkflow::hasBeenDeleted).invoke();
    assertThat(isDeleted).isTrue();
  }

  @Test
  public void shouldVerifyWorkflowSubscriptions() {
    var walletId1 = randomId();
    var walletId2 = randomId();
    createWallet(walletId1, 100);
    createWallet(walletId2, 100);
    var transferId1 = randomTransferId();
    var transferId2 = randomTransferId();
    var transfer1 = new Transfer(walletId1, walletId2, 10);
    var transfer2 = new Transfer(walletId1, walletId2, 20);

    componentClient
        .forWorkflow(transferId1)
        .method(TransferWorkflow::startTransfer)
        .invoke(transfer1);
    componentClient
        .forWorkflow(transferId2)
        .method(TransferWorkflow::startTransfer)
        .invoke(transfer2);

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var transferState1 = DummyTransferStore.get(TRANSFER_CONSUMER_STORE, transferId1);
              var transferState2 = DummyTransferStore.get(TRANSFER_CONSUMER_STORE, transferId2);

              assertThat(transferState1.transfer()).isEqualTo(transfer1);
              assertThat(transferState2.transfer()).isEqualTo(transfer2);

              var result = componentClient.forView().method(TransferView::getAll).invoke();
              assertThat(result.entries())
                  .contains(
                      new TransferView.TransferEntry(transferId1, true),
                      new TransferView.TransferEntry(transferId2, true));
            });

    componentClient.forWorkflow(transferId1).method(TransferWorkflow::delete).invoke();

    var state = componentClient.forWorkflow(transferId1).method(TransferWorkflow::get).invoke();
    assertThat(state).isEqualTo(TransferState.EMPTY);

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var transferState1 = DummyTransferStore.get(TRANSFER_CONSUMER_STORE, transferId1);
              assertThat(transferState1).isNull();

              var result = componentClient.forView().method(TransferView::getAll).invoke();
              assertThat(result.entries())
                  .contains(new TransferView.TransferEntry(transferId2, true))
                  .doesNotContain(new TransferView.TransferEntry(transferId1, true));
            });
  }

  @Test
  public void shouldTransferMoneyWithFraudDetection() {
    var walletId1 = randomId();
    var walletId2 = randomId();
    createWallet(walletId1, 100);
    createWallet(walletId2, 100);
    var transferId = randomTransferId();
    var transfer = new Transfer(walletId1, walletId2, 10);

    Message response =
        componentClient
            .forWorkflow(transferId)
            .method(TransferWorkflowWithFraudDetection::startTransfer)
            .invoke(transfer);

    assertThat(response.text()).contains("transfer started");

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var balance1 = getWalletBalance(walletId1);
              var balance2 = getWalletBalance(walletId2);

              assertThat(balance1).isEqualTo(90);
              assertThat(balance2).isEqualTo(110);
            });
  }

  @Test
  public void shouldTransferMoneyWithFraudDetectionAndManualAcceptance()
      throws InterruptedException {
    var walletId1 = randomId();
    var walletId2 = randomId();
    createWallet(walletId1, 100000);
    createWallet(walletId2, 100000);
    var transferId = randomTransferId();
    var transfer = new Transfer(walletId1, walletId2, 1000);

    Message response =
        componentClient
            .forWorkflow(transferId)
            .method(TransferWorkflowWithFraudDetection::startTransfer)
            .invoke(transfer);

    assertThat(response.text()).contains("transfer started");

    Awaitility.await()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var transferState =
                  componentClient
                      .forWorkflow(transferId)
                      .method(TransferWorkflowWithFraudDetection::getTransferState)
                      .invoke();

              assertThat(transferState.finished()).isFalse();
              assertThat(transferState.accepted()).isFalse();
              assertThat(transferState.lastStep()).isEqualTo("fraud-detection");
            });

    Awaitility.await()
        .atMost(10, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              List<String> workflowSteps =
                  telemetryReader.getWorkflowSteps(
                      TransferWorkflowWithFraudDetection.class, transferId);
              assertThat(workflowSteps).containsOnly("detectFraud");
            });

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              Message acceptedResponse =
                  componentClient
                      .forWorkflow(transferId)
                      .method(TransferWorkflowWithFraudDetection::acceptTransfer)
                      .invoke();

              assertThat(acceptedResponse.text()).isEqualTo("transfer accepted");
            });

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var balance1 = getWalletBalance(walletId1);
              var balance2 = getWalletBalance(walletId2);

              assertThat(balance1).isEqualTo(99000);
              assertThat(balance2).isEqualTo(101000);
            });

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              List<String> workflowStepsAfterAcceptation =
                  telemetryReader.getWorkflowSteps(
                      TransferWorkflowWithFraudDetection.class, transferId);
              assertThat(workflowStepsAfterAcceptation)
                  .containsOnly("detectFraud", "withdraw", "deposit");
            });
  }

  @Test
  public void shouldNotTransferMoneyWhenFraudDetectionRejectTransfer() {
    var walletId1 = randomId();
    var walletId2 = randomId();
    createWallet(walletId1, 100);
    createWallet(walletId2, 100);
    var transferId = randomTransferId();
    var transfer = new Transfer(walletId1, walletId2, 1000000);

    Message response =
        componentClient
            .forWorkflow(transferId)
            .method(TransferWorkflowWithFraudDetection::startTransfer)
            .invoke(transfer);

    assertThat(response.text()).contains("transfer started");

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var balance1 = getWalletBalance(walletId1);
              var balance2 = getWalletBalance(walletId2);

              assertThat(balance1).isEqualTo(100);
              assertThat(balance2).isEqualTo(100);

              var transferState =
                  componentClient
                      .forWorkflow(transferId)
                      .method(TransferWorkflowWithFraudDetection::getTransferState)
                      .invoke();

              assertThat(transferState.finished()).isTrue();
              assertThat(transferState.accepted()).isFalse();
              assertThat(transferState.lastStep()).isEqualTo("fraud-detection");
            });
  }

  @Test
  public void shouldRecoverFailingCounterWorkflowWithDefaultRecoverStrategy() {
    // given
    var counterId = randomId();
    var workflowId = randomId();

    // when
    Message response =
        componentClient
            .forWorkflow(workflowId)
            .method(WorkflowWithDefaultRecoverStrategy::startFailingCounter)
            .invoke(counterId);

    assertThat(response.text()).isEqualTo("workflow started");

    // then
    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              Integer counterValue = getFailingCounterValue(counterId);
              assertThat(counterValue).isEqualTo(3);
            });

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var state =
                  componentClient
                      .forWorkflow(workflowId)
                      .method(WorkflowWithDefaultRecoverStrategy::get)
                      .invoke();

              assertThat(state.finished()).isTrue();
            });
  }

  @Test
  public void shouldRecoverFailingCounterWorkflowWithRecoverStrategy() {
    // given
    var counterId = randomId();
    var workflowId = randomId();

    // when
    Message response =
        componentClient
            .forWorkflow(workflowId)
            .method(WorkflowWithRecoverStrategy::startFailingCounter)
            .invoke(counterId);

    assertThat(response.text()).isEqualTo("workflow started");

    // then
    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              Integer counterValue = getFailingCounterValue(counterId);
              assertThat(counterValue).isEqualTo(3);
            });

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var state =
                  componentClient
                      .forWorkflow(workflowId)
                      .method(WorkflowWithRecoverStrategy::get)
                      .invoke();

              assertThat(state.finished()).isTrue();
            });
  }

  @Test
  public void shouldRecoverWorkflowTimeout() {
    // given
    var counterId = randomId();
    var workflowId = randomId();

    // when
    Message response =
        componentClient
            .forWorkflow(workflowId)
            .method(WorkflowWithTimeout::startFailingCounter)
            .invoke(counterId);

    assertThat(response.text()).isEqualTo("workflow started");

    // then
    Awaitility.await()
        .ignoreExceptions()
        .atMost(15, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              Integer counterValue = getFailingCounterValue(counterId);
              assertThat(counterValue).isEqualTo(12345);
            });

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var state =
                  componentClient.forWorkflow(workflowId).method(WorkflowWithTimeout::get).invoke();
              assertThat(state.finished()).isTrue();
            });
  }

  @Test
  public void shouldRecoverWorkflowStepTimeout() {
    // given
    var counterId = randomId();
    var workflowId = randomId();

    // when
    Message response =
        componentClient
            .forWorkflow(workflowId)
            .method(WorkflowWithStepTimeout::startFailingCounter)
            .invoke(counterId);

    assertThat(response.text()).isEqualTo("workflow started");

    // then
    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var state =
                  componentClient
                      .forWorkflow(workflowId)
                      .method(WorkflowWithStepTimeout::get)
                      .invoke();

              assertThat(state.value()).isEqualTo(2);
              assertThat(state.finished()).isTrue();
            });
  }

  @Test
  public void shouldRecoverWorkflowPauseTimeout() {
    // given
    var counterId = randomId();
    var workflowId = randomId();

    // when
    Message response =
        componentClient
            .forWorkflow(workflowId)
            .method(WorkflowWithStepTimeout::startPausedCounter)
            .invoke(counterId);

    assertThat(response.text()).isEqualTo("workflow started");

    // then
    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var state =
                  componentClient
                      .forWorkflow(workflowId)
                      .method(WorkflowWithStepTimeout::get)
                      .invoke();

              assertThat(state.value()).isEqualTo(1234);
              assertThat(state.finished()).isTrue();
            });
  }

  private void assertStateAfterPauseTimeout(
      WorkflowWithPauseTimeout.Scenario scenario, String expectedState) {
    var workflowId = randomId();

    componentClient
        .forWorkflow(workflowId)
        .method(WorkflowWithPauseTimeout::start)
        .invoke(scenario);

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var state =
                  componentClient
                      .forWorkflow(workflowId)
                      .method(WorkflowWithPauseTimeout::get)
                      .invoke();

              assertThat(state).isEqualTo(expectedState);
            });
  }

  @Test
  public void shouldEndOnPauseTimeout() {
    assertStateAfterPauseTimeout(WorkflowWithPauseTimeout.Scenario.END, "ended");
  }

  @Test
  public void shouldTransitionToStepOnPauseTimeout() {
    assertStateAfterPauseTimeout(WorkflowWithPauseTimeout.Scenario.STEP, "ended by step");
  }

  @Test
  public void shouldDeleteOnPauseTimeout() {
    assertStateAfterPauseTimeout(WorkflowWithPauseTimeout.Scenario.DELETE, "deleted");
  }

  @Test
  public void shouldPauseAgainOnPauseTimeout() {
    assertStateAfterPauseTimeout(
        WorkflowWithPauseTimeout.Scenario.PAUSE_AGAIN, "ended by second timeout");
  }

  @Test
  public void shouldPassInputToPauseTimeoutHandler() {
    assertStateAfterPauseTimeout(WorkflowWithPauseTimeout.Scenario.INPUT, "input");
  }

  @Test
  public void shouldRetryPauseTimeoutHandlerAfterError() {
    assertStateAfterPauseTimeout(WorkflowWithPauseTimeout.Scenario.ERROR, "ended after 2 calls");
  }

  @Test
  public void failWhenPauseTimeoutHandlerIsNotPublic() {
    var exc =
        Assertions.assertThrows(
            CorrelatedRuntimeException.class,
            () ->
                componentClient
                    .forWorkflow(randomId())
                    .method(WorkflowWithPauseTimeout::start)
                    .invoke(WorkflowWithPauseTimeout.Scenario.NOT_PUBLIC));

    assertThat(exc.getMessage())
        .contains("Pause timeout handler [notPublicOnTimeout]")
        .contains("must be public");
  }

  @Test
  public void shouldUpdateStateWhilePausedAndKeepPauseTimeout() throws InterruptedException {
    // given
    var workflowId = randomId();
    var workflow = componentClient.forWorkflow(workflowId);
    var pauseTimeout = WorkflowWithPausedStateUpdate.PAUSE_TIMEOUT;

    var startedAt = Instant.now();
    assertThat(workflow.method(WorkflowWithPausedStateUpdate::start).invoke()).isEqualTo("started");

    // when
    Thread.sleep(Duration.between(Instant.now(), startedAt.plusSeconds(2)));
    assertThat(workflow.method(WorkflowWithPausedStateUpdate::add).invoke("a"))
        .isEqualTo("added a");

    Thread.sleep(Duration.between(Instant.now(), startedAt.plusSeconds(4)));
    var lastAddAt = Instant.now();
    assertThat(workflow.method(WorkflowWithPausedStateUpdate::add).invoke("b"))
        .isEqualTo("added b");

    // then
    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var state = workflow.method(WorkflowWithPausedStateUpdate::get).invoke();
              assertThat(state.finished()).isTrue();
              assertThat(state.values()).containsExactly("a", "b");

              var timedOutAt = state.timedOutAt().orElseThrow();
              assertThat(timedOutAt).isAfterOrEqualTo(startedAt.plus(pauseTimeout));
              assertThat(timedOutAt).isBefore(lastAddAt.plus(pauseTimeout));
            });
  }

  @Test
  public void shouldRejectStateUpdateWithoutTransitionWhenNotStarted() {
    // given
    var workflow = componentClient.forWorkflow(randomId());

    // when
    assertThatIllegalArgumentException()
        .isThrownBy(() -> workflow.method(WorkflowWithPausedStateUpdate::add).invoke("a"))
        .withMessageContaining(
            "Updating state without a transition is not allowed"
                + " for a workflow that has not started");

    // then
    var exception =
        Assertions.assertThrows(
            CommandException.class,
            () -> workflow.method(WorkflowWithPausedStateUpdate::get).invoke());
    assertThat(exception.getMessage()).isEqualTo("not started");
  }

  @Test
  public void shouldRejectStateUpdateWithoutTransitionWhenFinished() {
    // given
    var workflow = componentClient.forWorkflow(randomId());
    workflow.method(WorkflowWithPausedStateUpdate::start).invoke();
    workflow.method(WorkflowWithPausedStateUpdate::add).invoke("a");
    assertThat(workflow.method(WorkflowWithPausedStateUpdate::finish).invoke())
        .isEqualTo("finished");

    // when
    assertThatIllegalArgumentException()
        .isThrownBy(() -> workflow.method(WorkflowWithPausedStateUpdate::add).invoke("b"))
        .withMessageContaining("Updating state is not allowed for a finished workflow");

    // then
    var state = workflow.method(WorkflowWithPausedStateUpdate::get).invoke();
    assertThat(state.finished()).isTrue();
    assertThat(state.values()).containsExactly("a");
  }

  @Test
  public void shouldUseTimerInWorkflowDefinition() {
    // given
    var counterId = randomId();
    var workflowId = randomId();

    // when
    Message response =
        componentClient
            .forWorkflow(workflowId)
            .method(WorkflowWithTimer::startFailingCounter)
            .invoke(counterId);

    assertThat(response.text()).isEqualTo("workflow started");

    // then
    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var state =
                  componentClient.forWorkflow(workflowId).method(WorkflowWithTimer::get).invoke();

              assertThat(state.finished()).isTrue();
              assertThat(state.value()).isEqualTo(12);
            });
  }

  @Test
  public void shouldNotUpdateWorkflowStateAfterEndTransition() {
    // given
    var workflowId = randomId();
    componentClient.forWorkflow(workflowId).method(DummyWorkflow::startAndFinish).invoke();

    assertThat(componentClient.forWorkflow(workflowId).method(DummyWorkflow::get).invoke())
        .isEqualTo(10);

    // when
    try {
      componentClient.forWorkflow(workflowId).method(DummyWorkflow::update).invoke();
    } catch (RuntimeException exception) {
      // ignore "500 Internal Server Error" exception from the proxy
    }

    // then
    assertThat(componentClient.forWorkflow(workflowId).method(DummyWorkflow::get).invoke())
        .isEqualTo(10);
  }

  @Test
  public void shouldRunWorkflowStepWithoutInitialState() {
    // given
    var workflowId = randomId();

    // when
    String response =
        componentClient.forWorkflow(workflowId).method(WorkflowWithoutInitialState::start).invoke();

    assertThat(response).contains("ok");

    // then
    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var state =
                  componentClient
                      .forWorkflow(workflowId)
                      .method(WorkflowWithoutInitialState::get)
                      .invoke();
              assertThat(state).contains("success");
            });
  }

  @Test
  public void shouldAllowHierarchyWorkflow() {
    var workflowId = randomId();

    componentClient.forWorkflow(workflowId).method(TextWorkflow::setText).invoke("text");

    Awaitility.await()
        .ignoreExceptions()
        .atMost(20, TimeUnit.of(SECONDS))
        .untilAsserted(
            () -> {
              var result =
                  componentClient.forWorkflow(workflowId).method(TextWorkflow::getText).invoke();
              assertThat(result).isEqualTo(Optional.of("text[concrete][abstract][interface]"));
            });
  }

  @Test
  public void shouldBeCallableWithGenericParameter() {
    var workflowId = randomId();
    String response1 =
        componentClient
            .forWorkflow(workflowId)
            .method(TransferWorkflow::genericStringsCall)
            .invoke(List.of("somestring"))
            .text();

    assertThat(response1).isEqualTo("genericCall ok");

    String response2 =
        componentClient
            .forWorkflow(workflowId)
            .method(TransferWorkflow::genericCall)
            .invoke(List.of(new TransferWorkflow.SomeClass("somestring")))
            .text();

    assertThat(response2).isEqualTo("genericCall ok");
  }

  @Test
  public void commandHandlerShouldBeRunningOnVirtualThread() {
    var result =
        componentClient
            .forWorkflow(randomId())
            .method(TransferWorkflow::commandHandlerIsOnVirtualThread)
            .invoke();
    assertThat(result).isTrue();
  }

  @Test
  public void failWhenCallingOtherWorkflowStep() {

    var exc1 =
        Assertions.assertThrows(
            CorrelatedRuntimeException.class,
            () ->
                componentClient
                    .forWorkflow(randomId())
                    .method(WorkflowCallingOtherWorkflowStep::start)
                    .invoke());

    assertThat(exc1.getMessage())
        .contains(
            "Workflow [akkajavasdk.components.workflowentities.WorkflowCallingOtherWorkflowStep]"
                + " calls step [counterStep] from another class"
                + " [akkajavasdk.components.workflowentities.WorkflowWithTimeout], which is not"
                + " allowed.");
  }

  @Test
  public void failWhenWorkflowTimeoutSettingCallingOtherWorkflowStep() {

    var expectedCause =
        "Workflow"
            + " [akkajavasdk.components.workflowentities.WorkflowTimeoutSettingCallingOtherWorkflowStep]"
            + " settings refers to step [counterStep] from another class"
            + " [akkajavasdk.components.workflowentities.WorkflowWithTimeout], which is not"
            + " allowed.";

    LoggingTestKit.error("configuration failed")
        .withCustom(event -> hasCauseMessage(event, expectedCause))
        .expect(
            testKit.getActorSystem(),
            () ->
                componentClient
                    .forWorkflow(randomId())
                    .method(WorkflowTimeoutSettingCallingOtherWorkflowStep::start)
                    .invokeAsync());
  }

  @Test
  public void failWhenWorkflowStepSettingCallingOtherWorkflowStep() {

    var expectedCause =
        "Workflow"
            + " [akkajavasdk.components.workflowentities.WorkflowSettingCallingOtherWorkflowStep]"
            + " settings refers to step [counterStep] from another class"
            + " [akkajavasdk.components.workflowentities.WorkflowWithTimeout], which is not"
            + " allowed.";

    LoggingTestKit.error("configuration failed")
        .withCustom(event -> hasCauseMessage(event, expectedCause))
        .expect(
            testKit.getActorSystem(),
            () ->
                componentClient
                    .forWorkflow(randomId())
                    .method(WorkflowSettingCallingOtherWorkflowStep::start)
                    .invokeAsync());
  }

  private static boolean hasCauseMessage(LoggingEvent event, String expected) {
    return event.getThrowable().map(cause -> expected.equals(cause.getMessage())).orElse(false);
  }

  @Test
  public void failWhenCallingOtherWorkflowCommandHandler() {

    var exc1 =
        Assertions.assertThrows(
            CorrelatedRuntimeException.class,
            () ->
                componentClient
                    .forWorkflow(randomId())
                    .method(WorkflowCallingOtherWorkflowCommandHandler::start)
                    .invoke());

    assertThat(exc1.getMessage())
        .contains(
            "Workflow"
                + " [akkajavasdk.components.workflowentities.WorkflowCallingOtherWorkflowCommandHandler]"
                + " calls command handler [test] from another class"
                + " [akkajavasdk.components.workflowentities.WorkflowWithTimeout], which is not"
                + " allowed.");
  }

  @Test
  public void shouldTestExceptions() {
    var exc1 =
        Assertions.assertThrows(
            CommandException.class,
            () ->
                componentClient
                    .forWorkflow("1")
                    .method(TransferWorkflow::run)
                    .invoke("errorMessage"));
    assertThat(exc1.getMessage()).isEqualTo("errorMessage");

    var exc2 =
        Assertions.assertThrows(
            CommandException.class,
            () ->
                componentClient
                    .forWorkflow("1")
                    .method(TransferWorkflow::run)
                    .invoke("errorCommandException"));
    assertThat(exc2.getMessage()).isEqualTo("errorCommandException");

    var exc3 =
        Assertions.assertThrows(
            MyException.class,
            () ->
                componentClient
                    .forWorkflow("1")
                    .method(TransferWorkflow::run)
                    .invoke("errorMyException"));

    assertThat(exc3.getMessage()).isEqualTo("errorMyException");
    assertThat(exc3.getData()).isEqualTo(new MyException.SomeData("some data"));

    var exc4 =
        Assertions.assertThrows(
            MyException.class,
            () ->
                componentClient
                    .forWorkflow("1")
                    .method(TransferWorkflow::run)
                    .invoke("throwMyException"));

    assertThat(exc4.getMessage()).isEqualTo("throwMyException");
    assertThat(exc4.getData()).isEqualTo(new MyException.SomeData("some data"));

    var exc5 =
        Assertions.assertThrows(
            RuntimeException.class,
            () ->
                componentClient
                    .forWorkflow("1")
                    .method(TransferWorkflow::run)
                    .invoke("throwRuntimeException"));

    assertThat(exc5.getMessage())
        .contains(
            "exception while processing [Run]: unexpected failure: java.lang.RuntimeException:"
                + " throwRuntimeException");
  }

  private String randomTransferId() {
    return randomId();
  }

  private static String randomId() {
    return UUID.randomUUID().toString();
  }

  private Integer getFailingCounterValue(String counterId) {
    return componentClient
        .forEventSourcedEntity(counterId)
        .method(FailingCounterEntity::get)
        .invoke();
  }

  private void createWallet(String walletId, int amount) {
    componentClient.forKeyValueEntity(walletId).method(WalletEntity::create).invoke(amount);
  }

  private int getWalletBalance(String walletId) {
    return componentClient.forKeyValueEntity(walletId).method(WalletEntity::get).invoke().value;
  }
}
