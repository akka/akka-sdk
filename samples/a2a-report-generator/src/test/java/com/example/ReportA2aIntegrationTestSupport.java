package com.example;

import static org.assertj.core.api.Assertions.assertThat;

import akka.http.javadsl.model.ContentTypes;
import akka.http.javadsl.model.StatusCodes;
import akka.javasdk.http.StrictResponse;
import akka.javasdk.testkit.TestKitSupport;
import akka.util.ByteString;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

abstract class ReportA2aIntegrationTestSupport extends TestKitSupport {

  protected static final String QUESTION =
    "The draft is ready. What should the report focus on?";

  protected static final ObjectMapper mapper = new ObjectMapper();

  protected static String bearerTokenOf(String subject) throws Exception {
    return bearerTokenWith(Map.of("iss", "my-issuer", "sub", subject));
  }

  protected static String bearerTokenWith(Map<String, String> claims) throws Exception {
    // algorithm none, the testkit does not validate a signature
    var header = Base64.getUrlEncoder().encodeToString("{\"alg\": \"none\"}".getBytes());
    var payload = Base64.getUrlEncoder().encodeToString(mapper.writeValueAsBytes(claims));

    return "Bearer " + header + "." + payload;
  }

  protected static String replyRequest(String method, String taskId, String text) {
    return """
    {
      "jsonrpc": "2.0",
      "id": 1,
      "method": "%s",
      "params": {
        "message": {
          "messageId": "m2",
          "taskId": "%s",
          "role": "ROLE_USER",
          "parts": [{ "text": "%s" }]
        }
      }
    }
    """.formatted(method, taskId, text);
  }

  protected JsonNode getTask(String taskId) throws Exception {
    return post(taskRequest("GetTask", taskId));
  }

  protected static String messageRequest(String method, String text) {
    return """
    {
      "jsonrpc": "2.0",
      "id": 1,
      "method": "%s",
      "params": {
        "message": {
          "messageId": "m1",
          "role": "ROLE_USER",
          "parts": [{ "text": "%s" }]
        }
      }
    }
    """.formatted(method, text);
  }

  protected static String taskRequest(String method, String taskId) {
    return """
    {
      "jsonrpc": "2.0",
      "id": 1,
      "method": "%s",
      "params": { "id": "%s" }
    }
    """.formatted(method, taskId);
  }

  protected JsonNode post(String body) throws Exception {
    return post(body, bearerTokenOf("alice"));
  }

  protected JsonNode post(String body, String token) throws Exception {
    return mapper.readTree(postForBody(body, token));
  }

  protected List<JsonNode> stream(String body) throws Exception {
    return stream(body, bearerTokenOf("alice"));
  }

  /** The results of all server-sent events, after the stream closed. */
  protected List<JsonNode> stream(String body, String token) throws Exception {
    var events = new ArrayList<JsonNode>();

    for (var line : postForBody(body, token).lines().toList()) {
      if (line.startsWith("data:")) {
        events.add(mapper.readTree(line.substring("data:".length())).get("result"));
      }
    }

    return events;
  }

  protected String postForBody(String body, String token) {
    var response = call(body, token);
    assertThat(response.status()).isEqualTo(StatusCodes.OK);

    return response.body().utf8String();
  }

  protected StrictResponse<ByteString> call(String body, String token) {
    return httpClient
      .POST("/a2a/report")
      .addHeader("A2A-Version", "1.0")
      .addHeader("Authorization", token)
      .withRequestBody(ContentTypes.APPLICATION_JSON, body.getBytes(StandardCharsets.UTF_8))
      .invoke();
  }

  /** Compares the statuses of two tasks or updates, without the generated message id. */
  protected static void assertSameStatus(JsonNode actual, JsonNode expected) {
    assertThat(taskState(actual)).isEqualTo(taskState(expected));
    assertThat(statusText(actual)).isEqualTo(statusText(expected));
    assertThat(statusTimestamp(actual)).isEqualTo(statusTimestamp(expected));
  }

  protected static String taskState(JsonNode task) {
    return task.get("status").get("state").asText();
  }

  protected static Instant statusTimestamp(JsonNode task) {
    return Instant.parse(task.get("status").get("timestamp").asText());
  }

  protected static String statusText(JsonNode task) {
    return partText(task.get("status").get("message"));
  }

  protected static String partText(JsonNode node) {
    return node.get("parts").get(0).get("text").asText();
  }
}
