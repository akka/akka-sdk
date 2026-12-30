package com.example;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import akka.http.javadsl.model.ContentTypes;
import akka.http.javadsl.model.StatusCodes;
import akka.javasdk.CommandException;
import akka.javasdk.testkit.TestKit;
import com.example.api.ReportA2aEndpoint;
import com.example.application.ReportWorkflow;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

public class ReportA2aEndpointIntegrationTest extends ReportA2aIntegrationTestSupport {

  private static final String CARD_PATH = "/a2a/report/.well-known/agent-card.json";

  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT.withAdditionalConfig(
      """
      report.short-updates = 10
      report.long-updates = 10
      report.question-after = 3
      report.update-delay = 1s
      """
    );
  }

  @Test
  public void serveAgentCard() throws Exception {
    var response = httpClient
      .GET(CARD_PATH)
      .addHeader("Authorization", bearerTokenOf("alice"))
      .invoke();
    assertThat(response.status()).isEqualTo(StatusCodes.OK);

    var card = mapper.readTree(response.body().utf8String());
    assertThat(card.get("name").asText()).isEqualTo("Report Generator");
    assertThat(card.get("skills").get(0).get("id").asText()).isEqualTo("short-report");
    assertThat(card.get("skills").get(1).get("id").asText()).isEqualTo("long-report");
    assertThat(card.get("capabilities").get("streaming").asBoolean()).isTrue();
  }

  @Test
  public void answerBlankTopicWithAMessage() throws Exception {
    assertThat(messageText(sendMessage(" "))).isEqualTo("Send the topic of the report.");
  }

  @Test
  public void answerLongReportWithoutATopicWithAMessage() throws Exception {
    for (var text : List.of("Long report:", "Long report: ")) {
      assertThat(messageText(sendMessage(text))).isEqualTo("Send the topic of the report.");
    }
  }

  @Test
  public void answerTopicWithAWorkingTask() throws Exception {
    var task = sendMessage("solar").get("result").get("task");

    assertThat(task.get("id").asText()).isNotEmpty();
    assertThat(taskState(task)).isEqualTo("TASK_STATE_WORKING");
  }

  @Test
  public void answerMessageForARunningTaskWithTheTask() throws Exception {
    var started = sendMessage("solar").get("result").get("task");
    var taskId = started.get("id").asText();

    for (var text : List.of("wind", " ")) {
      var task = post(replyRequest("SendMessage", taskId, text)).get("result").get("task");

      assertThat(task.get("id").asText()).isEqualTo(taskId);
      assertThat(taskState(task)).isEqualTo("TASK_STATE_WORKING");
      assertThat(statusText(task)).isNotEqualTo("Continuing the report with your input.");
    }
  }

  @Test
  public void streamARunningTaskAfterAMessage() throws Exception {
    var taskId = startTaskAs("alice");

    var events = stream(replyRequest("SendStreamingMessage", taskId, "wind"));

    assertThat(events.getFirst().get("task").get("id").asText()).isEqualTo(taskId);
    assertThat(taskState(events.getLast().get("statusUpdate"))).isEqualTo(
      "TASK_STATE_COMPLETED"
    );
  }

  @Test
  public void generateContextIdForFirstMessage() throws Exception {
    var task = sendMessage("solar").get("result").get("task");

    assertThat(task.get("contextId").asText()).isNotEmpty();
  }

  @Test
  public void keepContextIdOfTheCaller() throws Exception {
    var response = post(
      """
      {
        "jsonrpc": "2.0",
        "id": 1,
        "method": "SendMessage",
        "params": {
          "message": {
            "messageId": "m1",
            "contextId": "ctx-1",
            "role": "ROLE_USER",
            "parts": [{ "text": "solar" }]
          }
        }
      }
      """
    );

    var task = response.get("result").get("task");
    assertThat(task.get("contextId").asText()).isEqualTo("ctx-1");
  }

  @Test
  public void completeTheTask() throws Exception {
    var started = sendMessage("solar").get("result").get("task");
    var taskId = started.get("id").asText();

    Awaitility.await()
      .atMost(60, TimeUnit.SECONDS)
      .untilAsserted(() -> {
        var task = getTask(taskId).get("result");

        assertThat(taskState(task)).isEqualTo("TASK_STATE_COMPLETED");
        assertThat(artifactText(task)).startsWith("Report: solar");
        assertThat(task.get("contextId")).isEqualTo(started.get("contextId"));
        assertThat(statusTimestamp(task)).isAfter(statusTimestamp(started));
      });
  }

  @Test
  public void answerUnknownTaskWithTaskNotFound() throws Exception {
    var response = getTask(UUID.randomUUID().toString());

    assertThat(response.get("error").get("code").asInt()).isEqualTo(-32001);
  }

  @Test
  public void answerInvalidTaskIdWithTaskNotFound() throws Exception {
    for (var taskId : List.of("a|b", "a".repeat(253))) {
      var response = getTask(taskId);

      assertThat(response.get("error").get("code").asInt()).isEqualTo(-32001);
    }
  }

  @Test
  public void streamTheTaskToCompletion() throws Exception {
    var events = stream(messageRequest("SendStreamingMessage", "solar"));

    var task = events.getFirst().get("task");
    assertThat(taskState(task)).isEqualTo("TASK_STATE_WORKING");

    var progress = events
      .subList(1, events.size() - 2)
      .stream()
      .map(event -> event.get("statusUpdate"))
      .toList();
    assertThat(progress).allSatisfy(update -> {
      assertThat(update.get("taskId")).isEqualTo(task.get("id"));
      assertThat(taskState(update)).isEqualTo("TASK_STATE_WORKING");
    });

    var allTexts = IntStream.rangeClosed(1, 10)
      .mapToObj(part -> "Finished part " + part + " of 10.")
      .toList();
    var progressTexts = progress.stream().map(update -> statusText(update)).toList();
    assertThat(progressTexts).hasSizeGreaterThanOrEqualTo(5);
    assertThat(allTexts).endsWith(progressTexts.toArray(String[]::new));

    var artifact = events.get(events.size() - 2).get("artifactUpdate").get("artifact");
    assertThat(partText(artifact)).startsWith("Report: solar");

    var completed = events.getLast().get("statusUpdate");
    assertThat(taskState(completed)).isEqualTo("TASK_STATE_COMPLETED");
  }

  @Test
  public void subscribeToARunningTask() throws Exception {
    var started = sendMessage("solar").get("result").get("task");
    var taskId = started.get("id").asText();

    var events = stream(taskRequest("SubscribeToTask", taskId));

    var task = events.getFirst().get("task");
    assertThat(task.get("id").asText()).isEqualTo(taskId);
    assertThat(taskState(task)).isEqualTo("TASK_STATE_WORKING");

    var completed = events.getLast().get("statusUpdate");
    assertThat(taskState(completed)).isEqualTo("TASK_STATE_COMPLETED");
  }

  @Test
  public void letTheOwnerReadAndFollowTheTask() throws Exception {
    var taskId = startTaskAs("alice");

    var task = post(taskRequest("GetTask", taskId), bearerTokenOf("alice")).get("result");
    assertThat(task.get("id").asText()).isEqualTo(taskId);
    assertThat(task.toString()).doesNotContain("alice");

    var events = stream(taskRequest("SubscribeToTask", taskId), bearerTokenOf("alice"));
    assertThat(events.getFirst().get("task").get("id").asText()).isEqualTo(taskId);
    assertThat(taskState(events.getLast().get("statusUpdate"))).isEqualTo(
      "TASK_STATE_COMPLETED"
    );
  }

  @Test
  public void hideTheTaskFromAnotherCaller() throws Exception {
    var taskId = startTaskAs("alice");
    var unknownTaskId = UUID.randomUUID().toString();

    for (var method : List.of("GetTask", "SubscribeToTask")) {
      var error = post(taskRequest(method, taskId), bearerTokenOf("bob")).get("error");
      assertThat(error.get("code").asInt()).isEqualTo(-32001);

      var unknownTask = post(taskRequest(method, unknownTaskId), bearerTokenOf("bob"));
      assertThat(error).isEqualTo(unknownTask.get("error"));
    }
  }

  @Test
  public void hideTheTaskFromAMessageOfAnotherCaller() throws Exception {
    var taskId = startTaskAs("alice");
    var unknownTaskId = UUID.randomUUID().toString();

    for (var method : List.of("SendMessage", "SendStreamingMessage")) {
      var request = replyRequest(method, taskId, "wind");
      var error = post(request, bearerTokenOf("bob")).get("error");
      assertThat(error.get("code").asInt()).isEqualTo(-32001);

      var unknownRequest = replyRequest(method, unknownTaskId, "wind");
      var unknownTask = post(unknownRequest, bearerTokenOf("bob"));
      assertThat(error).isEqualTo(unknownTask.get("error"));
    }
  }

  @Test
  public void cancelARunningTask() throws Exception {
    var started = sendMessage("solar").get("result").get("task");
    var taskId = started.get("id").asText();

    var canceled = post(taskRequest("CancelTask", taskId)).get("result");

    assertThat(canceled.get("id").asText()).isEqualTo(taskId);
    assertThat(taskState(canceled)).isEqualTo("TASK_STATE_CANCELED");
    assertThat(canceled.get("status").has("message")).isFalse();
    assertThat(statusTimestamp(canceled)).isAfter(statusTimestamp(started));

    assertThat(getTask(taskId).get("result")).isEqualTo(canceled);
  }

  @Test
  public void endAnOpenStreamWhenTheTaskIsCanceled() throws Exception {
    var taskId = startTaskAs("alice");

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var openStream = executor.submit(() -> stream(taskRequest("SubscribeToTask", taskId)));
      awaitProgress(taskId);
      awaitProgress(taskId);

      var canceled = post(taskRequest("CancelTask", taskId)).get("result");
      assertThat(taskState(canceled)).isEqualTo("TASK_STATE_CANCELED");

      var events = openStream.get(30, TimeUnit.SECONDS);
      assertThat(taskState(events.getFirst().get("task"))).isEqualTo("TASK_STATE_WORKING");
      assertThat(events).hasSizeGreaterThan(2);

      var lastUpdate = events.getLast().get("statusUpdate");
      assertThat(lastUpdate.get("taskId").asText()).isEqualTo(taskId);
      assertThat(lastUpdate.get("status")).isEqualTo(canceled.get("status"));
    }
  }

  @Test
  public void rejectCancelOfACompletedTask() throws Exception {
    var events = stream(messageRequest("SendStreamingMessage", "solar"));
    var taskId = events.getFirst().get("task").get("id").asText();

    var response = post(taskRequest("CancelTask", taskId));

    assertThat(response.get("error").get("code").asInt()).isEqualTo(-32002);
    assertThat(taskState(getTask(taskId).get("result"))).isEqualTo("TASK_STATE_COMPLETED");
  }

  @Test
  public void rejectCancelOfACanceledTask() throws Exception {
    var taskId = startTaskAs("alice");
    var canceled = post(taskRequest("CancelTask", taskId)).get("result");

    var response = post(taskRequest("CancelTask", taskId));

    assertThat(response.get("error").get("code").asInt()).isEqualTo(-32002);
    assertThat(getTask(taskId).get("result")).isEqualTo(canceled);
  }

  @Test
  public void rejectCancelCommandOfAnEndedReport() throws Exception {
    var events = stream(messageRequest("SendStreamingMessage", "solar"));
    var taskId = events.getFirst().get("task").get("id").asText();
    var workflow = componentClient.forWorkflow(taskId);
    var ended = workflow.method(ReportWorkflow::get).invoke();

    assertThatThrownBy(() -> workflow.method(ReportWorkflow::cancel).invoke())
      .isInstanceOf(CommandException.class)
      .hasMessage("report already ended");

    assertThat(workflow.method(ReportWorkflow::get).invoke()).isEqualTo(ended);
  }

  @Test
  public void returnNoTaskWhenTheReportRejectsTheCancel() throws Exception {
    var taskId = startTaskAs("alice");
    var canceled = post(taskRequest("CancelTask", taskId)).get("result");
    assertThat(taskState(canceled)).isEqualTo("TASK_STATE_CANCELED");

    var endpoint = new ReportA2aEndpoint(componentClient);

    assertThat(endpoint.cancelTask(taskId)).isEmpty();
  }

  @Test
  public void rejectCancelByAnotherCaller() throws Exception {
    var taskId = startTaskAs("alice");
    var unknownTaskId = UUID.randomUUID().toString();

    var error = post(taskRequest("CancelTask", taskId), bearerTokenOf("bob")).get("error");
    assertThat(error.get("code").asInt()).isEqualTo(-32001);

    var unknownTask = post(taskRequest("CancelTask", unknownTaskId), bearerTokenOf("bob"));
    assertThat(error).isEqualTo(unknownTask.get("error"));

    awaitProgress(taskId);
  }

  @Test
  public void askForInputDuringALongReport() throws Exception {
    var events = stream(messageRequest("SendStreamingMessage", "Long report: solar"));

    var task = events.getFirst().get("task");
    assertThat(taskState(task)).isEqualTo("TASK_STATE_WORKING");

    var progress = events
      .subList(1, events.size() - 1)
      .stream()
      .map(event -> event.get("statusUpdate"))
      .toList();
    assertThat(progress).isNotEmpty();
    assertThat(progress).allSatisfy(
      update -> assertThat(taskState(update)).isEqualTo("TASK_STATE_WORKING")
    );
    assertThat(statusText(progress.getLast())).isEqualTo("Finished part 3 of 10.");

    var question = events.getLast().get("statusUpdate");
    assertThat(taskState(question)).isEqualTo("TASK_STATE_INPUT_REQUIRED");
    assertThat(statusText(question)).isEqualTo(QUESTION);

    var waiting = getTask(task.get("id").asText()).get("result");
    assertSameStatus(waiting, question);
  }

  @Test
  public void completeALongReportWithTheAnswer() throws Exception {
    var waiting = startWaitingTask("LONG REPORT: solar");
    var taskId = waiting.get("id").asText();

    var events = stream(replyRequest("SendStreamingMessage", taskId, "costs"));

    var continued = events.getFirst().get("task");
    assertThat(continued.get("id")).isEqualTo(waiting.get("id"));
    assertThat(continued.get("contextId")).isEqualTo(waiting.get("contextId"));
    assertThat(taskState(continued)).isEqualTo("TASK_STATE_WORKING");

    var states = events
      .stream()
      .filter(event -> event.has("statusUpdate"))
      .map(event -> taskState(event.get("statusUpdate")))
      .toList();
    assertThat(states).doesNotContain("TASK_STATE_INPUT_REQUIRED");
    assertThat(states.getLast()).isEqualTo("TASK_STATE_COMPLETED");

    var completed = getTask(taskId).get("result");
    assertThat(completed.get("contextId")).isEqualTo(waiting.get("contextId"));
    assertThat(artifactText(completed)).startsWith("Report: solar\nFocus: costs\n");
  }

  @Test
  public void returnTheWorkingTaskForAnAnswer() throws Exception {
    var waiting = startWaitingTask("Long report: solar");
    var taskId = waiting.get("id").asText();

    var continued = post(replyRequest("SendMessage", taskId, "costs"))
      .get("result")
      .get("task");

    assertThat(continued.get("id").asText()).isEqualTo(taskId);
    assertThat(taskState(continued)).isEqualTo("TASK_STATE_WORKING");
    assertThat(statusText(continued)).isEqualTo("Continuing the report with your input.");
    assertThat(statusTimestamp(continued)).isAfter(statusTimestamp(waiting));
  }

  @Test
  public void followAWaitingTaskAfterTheAnswer() throws Exception {
    var waiting = startWaitingTask("Long report: solar");
    var taskId = waiting.get("id").asText();
    var firstEvent = new CountDownLatch(1);

    var executor = Executors.newVirtualThreadPerTaskExecutor();
    try {
      var openStream = executor.submit(() -> subscribeToTask(taskId, firstEvent));
      assertThat(firstEvent.await(30, TimeUnit.SECONDS)).isTrue();

      var continued = post(replyRequest("SendMessage", taskId, "costs"))
        .get("result")
        .get("task");
      assertThat(taskState(continued)).isEqualTo("TASK_STATE_WORKING");

      var events = openStream.get(60, TimeUnit.SECONDS);
      var task = events.getFirst().get("task");
      assertThat(task.get("id").asText()).isEqualTo(taskId);
      assertSameStatus(task, waiting);
      assertThat(statusText(task)).isEqualTo(QUESTION);

      var completed = events.getLast().get("statusUpdate");
      assertThat(taskState(completed)).isEqualTo("TASK_STATE_COMPLETED");

      var progress = events
        .subList(1, events.size() - 2)
        .stream()
        .map(event -> event.get("statusUpdate"))
        .toList();
      assertThat(progress).isNotEmpty();
      assertThat(progress).allSatisfy(
        update -> assertThat(taskState(update)).isEqualTo("TASK_STATE_WORKING")
      );
      assertThat(statusText(progress.getFirst())).isEqualTo("Finished part 4 of 10.");
      assertThat(statusText(progress.getLast())).isEqualTo("Finished part 10 of 10.");
    } finally {
      // interrupts the reader of a stream that is still open
      executor.shutdownNow();
    }
  }

  @Test
  public void keepWaitingAfterAnAnswerWithoutText() throws Exception {
    var waiting = startWaitingTask("Long report: solar");
    var taskId = waiting.get("id").asText();

    var task = post(replyRequest("SendMessage", taskId, " ")).get("result").get("task");

    assertThat(task.get("id").asText()).isEqualTo(taskId);
    assertSameStatus(task, waiting);
    assertSameStatus(getTask(taskId).get("result"), waiting);
  }

  @Test
  public void keepTheFirstAnswerAfterASecondAnswer() throws Exception {
    var taskId = startWaitingTask("Long report: solar").get("id").asText();

    var continued = post(replyRequest("SendMessage", taskId, "costs"))
      .get("result")
      .get("task");
    assertThat(taskState(continued)).isEqualTo("TASK_STATE_WORKING");

    var events = stream(replyRequest("SendStreamingMessage", taskId, "risks"));
    assertThat(events.getFirst().get("task").get("id").asText()).isEqualTo(taskId);
    assertThat(taskState(events.getLast().get("statusUpdate"))).isEqualTo(
      "TASK_STATE_COMPLETED"
    );

    var completed = getTask(taskId).get("result");
    assertThat(artifactText(completed)).startsWith("Report: solar\nFocus: costs\n");
  }

  @Test
  public void useOnlyOneOfTwoAnswers() throws Exception {
    var taskId = startWaitingTask("Long report: solar").get("id").asText();
    var answers = List.of("costs", "risks");

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var calls = answers
        .stream()
        .map(
          answer -> executor.submit(() -> post(replyRequest("SendMessage", taskId, answer)))
        )
        .toList();

      for (var call : calls) {
        var task = call.get(30, TimeUnit.SECONDS).get("result").get("task");

        assertThat(task.get("id").asText()).isEqualTo(taskId);
        assertThat(taskState(task)).isEqualTo("TASK_STATE_WORKING");
      }
    }

    Awaitility.await()
      .atMost(60, TimeUnit.SECONDS)
      .untilAsserted(
        () ->
          assertThat(taskState(getTask(taskId).get("result"))).isEqualTo(
            "TASK_STATE_COMPLETED"
          )
      );

    var report = artifactText(getTask(taskId).get("result"));
    var usedAnswers = answers.stream().filter(report::contains).toList();
    assertThat(usedAnswers).hasSize(1);
  }

  @Test
  public void rejectAnAnswerOfAnotherCaller() throws Exception {
    var waiting = startWaitingTask("Long report: solar");
    var taskId = waiting.get("id").asText();

    var request = replyRequest("SendMessage", taskId, "costs");
    var error = post(request, bearerTokenOf("bob")).get("error");

    assertThat(error.get("code").asInt()).isEqualTo(-32001);
    assertSameStatus(getTask(taskId).get("result"), waiting);
  }

  @Test
  public void cancelAWaitingTask() throws Exception {
    var taskId = startWaitingTask("Long report: solar").get("id").asText();

    var canceled = post(taskRequest("CancelTask", taskId)).get("result");
    assertThat(taskState(canceled)).isEqualTo("TASK_STATE_CANCELED");

    var answer = post(replyRequest("SendMessage", taskId, "costs"));
    assertThat(answer.get("error").get("code").asInt()).isEqualTo(-32004);
    assertThat(getTask(taskId).get("result")).isEqualTo(canceled);
  }

  @Test
  public void rejectCallsWithoutAToken() {
    var card = httpClient.GET(CARD_PATH).invoke();
    assertThat(card.status()).isEqualTo(StatusCodes.BAD_REQUEST);

    var message = httpClient
      .POST("/a2a/report")
      .addHeader("A2A-Version", "1.0")
      .withRequestBody(
        ContentTypes.APPLICATION_JSON,
        messageRequest("SendMessage", "solar").getBytes(StandardCharsets.UTF_8)
      )
      .invoke();
    assertThat(message.status()).isEqualTo(StatusCodes.BAD_REQUEST);
  }

  @Test
  public void rejectATokenWithoutASubject() throws Exception {
    var token = bearerTokenWith(Map.of("iss", "my-issuer"));
    var response = call(messageRequest("SendMessage", "solar"), token);

    assertThat(response.status()).isEqualTo(StatusCodes.FORBIDDEN);
  }

  @Test
  public void rejectATokenWithAnEmptySubject() throws Exception {
    var response = call(messageRequest("SendMessage", "solar"), bearerTokenOf(""));

    assertThat(response.status()).isEqualTo(StatusCodes.FORBIDDEN);
  }

  private String startTaskAs(String subject) throws Exception {
    var request = messageRequest("SendMessage", "solar");
    var response = post(request, bearerTokenOf(subject));

    return response.get("result").get("task").get("id").asText();
  }

  private JsonNode sendMessage(String text) throws Exception {
    return post(messageRequest("SendMessage", text));
  }

  /** Starts a task and returns it when it waits for input. */
  private JsonNode startWaitingTask(String text) throws Exception {
    var events = stream(messageRequest("SendStreamingMessage", text));
    var task = getTask(events.getFirst().get("task").get("id").asText()).get("result");
    assertThat(taskState(task)).isEqualTo("TASK_STATE_INPUT_REQUIRED");

    return task;
  }

  /** The events of the task, after the stream closed. The first one releases the latch. */
  private List<JsonNode> subscribeToTask(String taskId, CountDownLatch firstEvent)
    throws Exception {
    var uri = "http://" + testKit.getHost() + ":" + testKit.getPort() + "/a2a/report";
    var request = HttpRequest.newBuilder(URI.create(uri))
      .version(HttpClient.Version.HTTP_1_1)
      .header("A2A-Version", "1.0")
      .header("Authorization", bearerTokenOf("alice"))
      .header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(taskRequest("SubscribeToTask", taskId)))
      .build();

    try (var client = HttpClient.newHttpClient()) {
      var lines = client.send(request, HttpResponse.BodyHandlers.ofLines()).body().iterator();
      var events = new ArrayList<JsonNode>();

      while (lines.hasNext()) {
        var line = lines.next();
        if (line.startsWith("data:")) {
          events.add(mapper.readTree(line.substring("data:".length())).get("result"));
          firstEvent.countDown();
        }
      }

      return events;
    }
  }

  /** Waits until the working task has a new progress message. */
  private void awaitProgress(String taskId) throws Exception {
    var current = statusText(getTask(taskId).get("result"));

    Awaitility.await()
      .atMost(10, TimeUnit.SECONDS)
      .untilAsserted(() -> {
        var task = getTask(taskId).get("result");

        assertThat(taskState(task)).isEqualTo("TASK_STATE_WORKING");
        assertThat(statusText(task)).isNotEqualTo(current);
      });
  }

  private static String messageText(JsonNode response) {
    return response.get("result").get("message").get("parts").get(0).get("text").asText();
  }

  private static String artifactText(JsonNode task) {
    return partText(task.get("artifacts").get(0));
  }
}
