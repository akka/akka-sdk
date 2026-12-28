package com.example;

import static org.assertj.core.api.Assertions.assertThat;

import akka.http.javadsl.model.ContentTypes;
import akka.http.javadsl.model.StatusCodes;
import akka.javasdk.testkit.TestKitSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

public class ReportA2aEndpointIntegrationTest extends TestKitSupport {

  private static final ObjectMapper mapper = new ObjectMapper();

  @Test
  public void serveAgentCard() throws Exception {
    var response = httpClient.GET("/a2a/report/.well-known/agent-card.json").invoke();
    assertThat(response.status()).isEqualTo(StatusCodes.OK);

    var card = mapper.readTree(response.body().utf8String());
    assertThat(card.get("name").asText()).isEqualTo("Report Generator");
    assertThat(card.get("skills").get(0).get("id").asText()).isEqualTo("generate-report");
  }

  @Test
  public void answerBlankTopicWithAMessage() throws Exception {
    assertThat(messageText(sendMessage(" "))).isEqualTo("Send the topic of the report.");
  }

  @Test
  public void answerTopicWithAWorkingTask() throws Exception {
    var task = sendMessage("solar").get("result").get("task");

    assertThat(task.get("id").asText()).isNotEmpty();
    assertThat(taskState(task)).isEqualTo("TASK_STATE_WORKING");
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
      .atMost(30, TimeUnit.SECONDS)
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

  private JsonNode sendMessage(String text) throws Exception {
    return post(
      """
      {
        "jsonrpc": "2.0",
        "id": 1,
        "method": "SendMessage",
        "params": {
          "message": {
            "messageId": "m1",
            "role": "ROLE_USER",
            "parts": [{ "text": "%s" }]
          }
        }
      }
      """.formatted(text)
    );
  }

  private JsonNode getTask(String taskId) throws Exception {
    return post(
      """
      {
        "jsonrpc": "2.0",
        "id": 1,
        "method": "GetTask",
        "params": { "id": "%s" }
      }
      """.formatted(taskId)
    );
  }

  private JsonNode post(String body) throws Exception {
    var response = httpClient
      .POST("/a2a/report")
      .addHeader("A2A-Version", "1.0")
      .withRequestBody(ContentTypes.APPLICATION_JSON, body.getBytes(StandardCharsets.UTF_8))
      .invoke();
    assertThat(response.status()).isEqualTo(StatusCodes.OK);

    return mapper.readTree(response.body().utf8String());
  }

  private static String messageText(JsonNode response) {
    return response.get("result").get("message").get("parts").get(0).get("text").asText();
  }

  private static String taskState(JsonNode task) {
    return task.get("status").get("state").asText();
  }

  private static Instant statusTimestamp(JsonNode task) {
    return Instant.parse(task.get("status").get("timestamp").asText());
  }

  private static String artifactText(JsonNode task) {
    return task.get("artifacts").get(0).get("parts").get(0).get("text").asText();
  }
}
