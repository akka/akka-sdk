/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent.autonomous;

import static akka.javasdk.testkit.TestModelProvider.AutonomousAgentTools.completeTask;
import static akka.javasdk.testkit.TestModelProvider.AutonomousAgentTools.completeTaskJson;
import static akka.javasdk.testkit.TestModelProvider.AutonomousAgentTools.delegateTo;
import static akka.javasdk.testkit.TestModelProvider.AutonomousAgentTools.failTask;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import akka.javasdk.agent.SessionMemoryEntity;
import akka.javasdk.agent.SessionMessage;
import akka.javasdk.agent.task.TaskStatus;
import akka.javasdk.testkit.TestKit;
import akka.javasdk.testkit.TestKitSupport;
import akka.javasdk.testkit.TestModelProvider;
import akka.javasdk.testkit.TestModelProvider.AiResponse;
import akkajavasdk.components.agent.FactCheckAgent;
import akkajavasdk.components.agent.SomeAgent;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Integration tests for basic task lifecycle, tool invocation, and request-based delegation
 * parameter unwrapping.
 */
public class TaskIntegrationTest extends TestKitSupport {

  private final TestModelProvider testAgentModel = new TestModelProvider();
  private final TestModelProvider toolModel = new TestModelProvider();
  private final TestModelProvider requestDelegatingModel = new TestModelProvider();
  private final TestModelProvider someAgentModel = new TestModelProvider();
  private final TestModelProvider factCheckAgentModel = new TestModelProvider();
  private final TestModelProvider templateDelegatingModel = new TestModelProvider();
  private final TestModelProvider teamWorkerModel = new TestModelProvider();

  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT
        .withAdditionalConfig("akka.javasdk.agent.openai.api-key = n/a")
        .withModelProvider(TestAutonomousAgent.class, testAgentModel)
        .withModelProvider(ToolUsingAgent.class, toolModel)
        .withModelProvider(RequestDelegatingAgent.class, requestDelegatingModel)
        .withModelProvider(SomeAgent.class, someAgentModel)
        .withModelProvider(FactCheckAgent.class, factCheckAgentModel)
        .withModelProvider(TemplateDelegatingAgent.class, templateDelegatingModel)
        .withModelProvider(TeamWorkerAgent.class, teamWorkerModel);
  }

  @AfterEach
  public void afterEach() {
    testAgentModel.reset();
    toolModel.reset();
    requestDelegatingModel.reset();
    someAgentModel.reset();
    factCheckAgentModel.reset();
    templateDelegatingModel.reset();
    teamWorkerModel.reset();
  }

  @Test
  public void shouldCompleteTaskWithTypedResult() {
    testAgentModel.fixedResponse(completeTask(new TestTasks.TestResult("42 is the answer.", 95)));

    var taskId =
        componentClient
            .forAutonomousAgent(TestAutonomousAgent.class, UUID.randomUUID().toString())
            .runSingleTask(TestTasks.TEST_TASK.instructions("What is the meaning of life?"));

    assertThat(taskId).isNotBlank();

    Awaitility.await()
        .ignoreExceptions()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.TEST_TASK);
              var result = snapshot.result().orElseThrow();
              assertThat(result.value()).isEqualTo("42 is the answer.");
              assertThat(result.score()).isEqualTo(95);
            });
  }

  @Test
  public void shouldCompleteTaskWithStringResult() {
    testAgentModel.fixedResponse(completeTask("The capital of France is Paris."));

    var taskId =
        componentClient
            .forAutonomousAgent(TestAutonomousAgent.class, UUID.randomUUID().toString())
            .runSingleTask(TestTasks.STRING_TASK.instructions("What is the capital of France?"));

    Awaitility.await()
        .ignoreExceptions()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.STRING_TASK);
              assertThat(snapshot.result()).contains("The capital of France is Paris.");
            });
  }

  @Test
  public void shouldCompleteTaskWithJsonStringResult() {
    testAgentModel.fixedResponse(
        completeTaskJson("{\"result\":\"The capital of France is Paris.\"}"));

    var taskId =
        componentClient
            .forAutonomousAgent(TestAutonomousAgent.class, UUID.randomUUID().toString())
            .runSingleTask(TestTasks.STRING_TASK.instructions("What is the capital of France?"));

    Awaitility.await()
        .ignoreExceptions()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.STRING_TASK);
              assertThat(snapshot.result()).contains("The capital of France is Paris.");
            });
  }

  @Test
  public void shouldCompleteTaskWithIntegerResult() {
    testAgentModel.fixedResponse(completeTask(42));

    var taskId =
        componentClient
            .forAutonomousAgent(TestAutonomousAgent.class, UUID.randomUUID().toString())
            .runSingleTask(TestTasks.INTEGER_TASK.instructions("What is the answer?"));

    Awaitility.await()
        .ignoreExceptions()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.INTEGER_TASK);
              assertThat(snapshot.result()).contains(42);
            });
  }

  @Test
  public void shouldCompleteTaskWithBooleanResult() {
    testAgentModel.fixedResponse(completeTask(true));

    var taskId =
        componentClient
            .forAutonomousAgent(TestAutonomousAgent.class, UUID.randomUUID().toString())
            .runSingleTask(TestTasks.BOOLEAN_TASK.instructions("Is the sky blue?"));

    Awaitility.await()
        .ignoreExceptions()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.BOOLEAN_TASK);
              assertThat(snapshot.result()).contains(true);
            });
  }

  @Test
  public void shouldFailTask() {
    testAgentModel.fixedResponse(failTask("Cannot answer this question."));

    var taskId =
        componentClient
            .forAutonomousAgent(TestAutonomousAgent.class, UUID.randomUUID().toString())
            .runSingleTask(TestTasks.TEST_TASK.instructions("Unanswerable question"));

    Awaitility.await()
        .ignoreExceptions()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.TEST_TASK);
              assertThat(snapshot.status().name()).isEqualTo("FAILED");
              assertThat(snapshot.failureReason()).contains("Cannot answer this question.");
            });
  }

  @Test
  public void shouldAcceptTaskThatTheTaskStoreAssignedToTheAgent() {
    testAgentModel.fixedResponse(completeTask(new TestTasks.TestResult("claimed", 7)));

    var agentId = UUID.randomUUID().toString();
    var taskId =
        componentClient
            .forTask(UUID.randomUUID().toString())
            .create(TestTasks.TEST_TASK.instructions("Do something."));
    // Simulate a restart between the claim and the acceptance: the task store holds the claim of
    // the agent, and the agent has not accepted the task.
    componentClient.forTask(taskId).assign(agentId);

    componentClient.forAutonomousAgent(TestAutonomousAgent.class, agentId).assignTasks(taskId);

    Awaitility.await()
        .ignoreExceptions()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.TEST_TASK);
              assertThat(snapshot.status().name()).isEqualTo("COMPLETED");
              assertThat(snapshot.result()).contains(new TestTasks.TestResult("claimed", 7));
            });
  }

  @Test
  public void shouldRejectTaskThatTheTaskStoreAssignedToAnotherOwner() {
    testAgentModel.fixedResponse(completeTask(new TestTasks.TestResult("claimed", 7)));

    var agentId = UUID.randomUUID().toString();
    var taskId =
        componentClient
            .forTask(UUID.randomUUID().toString())
            .create(TestTasks.TEST_TASK.instructions("Do something."));
    componentClient.forTask(taskId).assign("reviewer");

    var agentClient = componentClient.forAutonomousAgent(TestAutonomousAgent.class, agentId);
    assertThatThrownBy(() -> agentClient.assignTasks(taskId))
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("already assigned");

    var snapshot = componentClient.forTask(taskId).get(TestTasks.TEST_TASK);
    assertThat(snapshot.status().name()).isEqualTo("ASSIGNED");
  }

  @Test
  public void shouldUseToolsThenCompleteTask() {
    toolModel
        .whenMessage(msg -> msg.contains("today"))
        .reply(new TestModelProvider.ToolInvocationRequest("DateService_getToday", ""));

    toolModel
        .whenToolResult(result -> result.content().equals("2025-01-15") && !result.isError())
        .thenReply(
            result ->
                new AiResponse(
                    completeTask(new TestTasks.TestResult("Today is 2025-01-15.", 100))));

    var taskId =
        componentClient
            .forAutonomousAgent(ToolUsingAgent.class, UUID.randomUUID().toString())
            .runSingleTask(TestTasks.TEST_TASK.instructions("What is today's date?"));

    Awaitility.await()
        .ignoreExceptions()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.TEST_TASK);
              var result = snapshot.result().orElseThrow();
              assertThat(result.value()).isEqualTo("Today is 2025-01-15.");
              assertThat(result.score()).isEqualTo(100);
            });
  }

  @Test
  public void shouldSendAFailedToolCallToTheModelAndStoreItAsAnErrorResult() {
    toolModel.withMessageSelector(
        messages ->
            messages.stream()
                .filter(m -> m instanceof TestModelProvider.ToolResult)
                .findFirst()
                .orElse(messages.getLast()));
    toolModel
        .whenMessage(msg -> msg.contains("tomorrow"))
        .reply(new TestModelProvider.ToolInvocationRequest("DateService_getTomorrow", ""));

    toolModel
        .whenToolResult(TestModelProvider.ToolResult::isError)
        .thenReply(
            result -> new AiResponse(completeTask(new TestTasks.TestResult("No calendar.", 10))));

    var agentId = UUID.randomUUID().toString();
    var taskId =
        componentClient
            .forAutonomousAgent(ToolUsingAgent.class, agentId)
            .runSingleTask(TestTasks.TEST_TASK.instructions("What is tomorrow's date?"));

    Awaitility.await()
        .ignoreExceptions()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.TEST_TASK);
              assertThat(snapshot.result().orElseThrow().value()).isEqualTo("No calendar.");
            });

    Awaitility.await()
        .ignoreExceptions()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var history =
                  componentClient
                      .forEventSourcedEntity(agentId)
                      .method(SessionMemoryEntity::getHistory)
                      .invoke(new SessionMemoryEntity.GetHistoryCmd())
                      .messages();
              assertThat(history)
                  .filteredOn(SessionMessage.ToolCallResponse.class::isInstance)
                  .map(SessionMessage.ToolCallResponse.class::cast)
                  .anySatisfy(
                      response -> {
                        assertThat(response.name()).isEqualTo("DateService_getTomorrow");
                        assertThat(response.isError()).isTrue();
                      });
            });
  }

  @Test
  public void shouldUnwrapDelegatedCommandPayload() {
    requestDelegatingModel.withMessageSelector(
        messages ->
            messages.stream()
                .filter(m -> m instanceof TestModelProvider.ToolResult)
                .findFirst()
                .orElse(messages.getLast()));

    requestDelegatingModel
        .whenMessage(msg -> msg.contains("verify"))
        .reply(delegateTo(SomeAgent.class, "{\"question\":\"The sky is blue.\"}"));

    someAgentModel
        .whenMessage(msg -> msg.contains("The sky is blue."))
        .reply("Verified: the sky is indeed blue.");

    requestDelegatingModel
        .whenToolResult(result -> result.content().contains("sky is indeed blue"))
        .thenReply(
            result ->
                new AiResponse(completeTask(new TestTasks.TestResult("Claim verified.", 90))));

    var taskId =
        componentClient
            .forAutonomousAgent(RequestDelegatingAgent.class, UUID.randomUUID().toString())
            .runSingleTask(TestTasks.TEST_TASK.instructions("Please verify: the sky is blue."));

    Awaitility.await()
        .ignoreExceptions()
        .atMost(30, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.TEST_TASK);
              var result = snapshot.result().orElseThrow();
              assertThat(result.value()).isEqualTo("Claim verified.");
              assertThat(result.score()).isEqualTo(90);
            });
  }

  @Test
  public void shouldUnwrapTypedParameterWhenDelegatingToRequestBasedAgent() {
    requestDelegatingModel.withMessageSelector(
        messages ->
            messages.stream()
                .filter(m -> m instanceof TestModelProvider.ToolResult)
                .findFirst()
                .orElse(messages.getLast()));

    requestDelegatingModel
        .whenMessage(msg -> msg.contains("round"))
        .reply(
            delegateTo(
                FactCheckAgent.class,
                "{\"request\":{\"claim\":\"The earth is round.\",\"confidence\":95}}"));

    factCheckAgentModel
        .whenMessage(msg -> msg.contains("The earth is round.") && msg.contains("95"))
        .reply("Confirmed: the earth is round.");

    requestDelegatingModel
        .whenToolResult(result -> result.content().contains("Confirmed"))
        .thenReply(
            result ->
                new AiResponse(completeTask(new TestTasks.TestResult("Fact confirmed.", 95))));

    var taskId =
        componentClient
            .forAutonomousAgent(RequestDelegatingAgent.class, UUID.randomUUID().toString())
            .runSingleTask(TestTasks.TEST_TASK.instructions("Check: the earth is round."));

    Awaitility.await()
        .ignoreExceptions()
        .atMost(30, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.TEST_TASK);
              var result = snapshot.result().orElseThrow();
              assertThat(result.value()).isEqualTo("Fact confirmed.");
              assertThat(result.score()).isEqualTo(95);
            });
  }

  @Test
  public void shouldDelegateWithTaskTemplate() {
    // Coordinator delegates using TaskTemplate with template parameters
    templateDelegatingModel
        .whenMessage(msg -> msg.contains("Login"))
        .reply(
            delegateTo(
                TestTasks.WORK_ITEM,
                TeamWorkerAgent.class,
                Map.of("item", "Login page", "requirements", "OAuth support")));

    // Worker completes the delegated work item
    teamWorkerModel.fixedResponse(
        completeTask(new TestTasks.WorkItemResult("Login page", "Implemented OAuth login flow.")));

    // Coordinator synthesizes worker result into research result
    templateDelegatingModel
        .whenMessage(msg -> msg.contains("Continue working"))
        .reply(
            completeTask(
                new TestTasks.ResearchResult("Login Feature", "OAuth login flow implemented.")));

    var taskId =
        componentClient
            .forAutonomousAgent(TemplateDelegatingAgent.class, UUID.randomUUID().toString())
            .runSingleTask(TestTasks.RESEARCH.instructions("Implement Login page with OAuth"));

    Awaitility.await()
        .ignoreExceptions()
        .atMost(30, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.RESEARCH);
              var result = snapshot.result().orElseThrow();
              assertThat(result.title()).isEqualTo("Login Feature");
              assertThat(result.summary()).contains("OAuth");
            });
  }

  @Test
  public void shouldCancelTaskWhoseDependencyWasDeleted() {
    var dependencyId = UUID.randomUUID().toString();
    componentClient.forTask(dependencyId).create(TestTasks.TEST_TASK.instructions("First step."));
    componentClient.forTask(dependencyId).assign("reviewer");
    componentClient
        .forTask(dependencyId)
        .complete(TestTasks.TEST_TASK, new TestTasks.TestResult("first done", 1));
    componentClient.forTask(dependencyId).delete();

    testAgentModel.fixedResponse(completeTask(new TestTasks.TestResult("second done", 2)));

    var taskId =
        componentClient
            .forTask(UUID.randomUUID().toString())
            .create(TestTasks.TEST_TASK.instructions("Second step.").dependsOn(dependencyId));
    componentClient
        .forAutonomousAgent(TestAutonomousAgent.class, UUID.randomUUID().toString())
        .assignTasks(taskId);

    Awaitility.await()
        .ignoreExceptions()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              var snapshot = componentClient.forTask(taskId).get(TestTasks.TEST_TASK);
              assertThat(snapshot.status()).isEqualTo(TaskStatus.CANCELLED);
              assertThat(snapshot.failureReason().orElseThrow()).contains(dependencyId);
            });
  }
}
