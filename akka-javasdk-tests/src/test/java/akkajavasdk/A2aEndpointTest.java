/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk;

import static org.assertj.core.api.Assertions.assertThat;

import akka.http.javadsl.model.ContentTypes;
import akka.http.javadsl.model.StatusCodes;
import akka.javasdk.testkit.TestKitSupport;
import akkajavasdk.components.a2a.TestA2aEndpoint;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(Junit5LogCapturing.class)
public class A2aEndpointTest extends TestKitSupport {

  // A2A endpoints defined in akkajavasdk.components.a2a

  private static final ObjectMapper mapper = new ObjectMapper();

  private JsonNode sendMessage(String path, String text, String contextId) {
    return sendMessage(path, text, contextId, null);
  }

  private JsonNode sendMessage(String path, String text, String contextId, String authorization) {
    return parse(post(path, messageRequest("SendMessage", text, contextId), authorization));
  }

  private JsonNode replyToTask(String path, String text, String taskId, String contextId) {
    return parse(post(path, messageRequest("SendMessage", text, contextId, taskId), null));
  }

  private JsonNode getTask(String path, String taskId) {
    return parse(post(path, taskRequest("GetTask", taskId), null));
  }

  private static String messageRequest(String method, String text, String contextId) {
    return messageRequest(method, text, contextId, null);
  }

  private static String messageRequest(
      String method, String text, String contextId, String taskId) {
    var contextField = contextId == null ? "" : ",\"contextId\":\"" + contextId + "\"";
    var taskField = taskId == null ? "" : ",\"taskId\":\"" + taskId + "\"";
    return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\""
        + method
        + "\",\"params\":{\"message\":"
        + "{\"messageId\":\"m1\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\""
        + text
        + "\"}]"
        + contextField
        + taskField
        + "}}}";
  }

  private static String taskRequest(String method, String taskId) {
    return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\""
        + method
        + "\",\"params\":{\"id\":\""
        + taskId
        + "\"}}";
  }

  /** The results of all server-sent events of the response, after the stream closed. */
  private List<JsonNode> stream(String path, String body) {
    return post(path, body, null)
        .lines()
        .filter(line -> line.startsWith("data:"))
        .map(line -> parse(line.substring("data:".length())).get("result"))
        .toList();
  }

  private static JsonNode parse(String json) {
    try {
      return mapper.readTree(json);
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  private String post(String path, String body, String authorization) {
    var request = httpClient.POST(path).addHeader("A2A-Version", "1.0");
    if (authorization != null) request = request.addHeader("Authorization", authorization);
    var response =
        request
            .withRequestBody(ContentTypes.APPLICATION_JSON, body.getBytes(StandardCharsets.UTF_8))
            .invoke();
    assertThat(response.status()).isEqualTo(StatusCodes.OK);
    return response.body().utf8String();
  }

  private static String messageText(JsonNode response) {
    return response.get("result").get("message").get("parts").get(0).get("text").asText();
  }

  private static Instant statusTimestamp(JsonNode task) {
    return Instant.parse(task.get("status").get("timestamp").asText());
  }

  @Test
  public void serveAgentCard() throws Exception {
    var response = httpClient.GET("/a2a/test/.well-known/agent-card.json").invoke();
    assertThat(response.status()).isEqualTo(StatusCodes.OK);

    var card = mapper.readTree(response.body().utf8String());
    assertThat(card.get("name").asText()).isEqualTo("Test agent");
    assertThat(card.get("description").asText()).isEqualTo("An agent for the tests");
    assertThat(card.get("version").asText()).isEqualTo("1.2.3");
    assertThat(card.get("provider").get("organization").asText()).isEqualTo("Example Inc");
    var skill = card.get("skills").get(0);
    assertThat(skill.get("id").asText()).isEqualTo("echo");
    assertThat(skill.get("tags").get(0).asText()).isEqualTo("test");
    var iface = card.get("supportedInterfaces").get(0);
    assertThat(iface.get("protocolBinding").asText()).isEqualTo("JSONRPC");
    assertThat(iface.get("protocolVersion").asText()).isEqualTo("1.0");
    assertThat(iface.get("url").asText()).endsWith("/a2a/test");
    assertThat(card.get("capabilities").get("streaming").asBoolean()).isTrue();
  }

  @Test
  public void serveCardOfRootEndpointAtWellKnownPath() throws Exception {
    var response = httpClient.GET("/.well-known/agent-card.json").invoke();
    assertThat(response.status()).isEqualTo(StatusCodes.OK);
    var card = mapper.readTree(response.body().utf8String());
    assertThat(card.get("name").asText()).isEqualTo("Root agent");
    assertThat(card.has("provider")).isFalse();
    assertThat(card.get("capabilities").get("streaming").asBoolean()).isFalse();
  }

  @Test
  public void answerMessageAtRootEndpoint() {
    assertThat(messageText(sendMessage("/", "hello", null))).isEqualTo("root: hello");
  }

  @Test
  public void answerMessageWithAMessage() {
    var response = sendMessage("/a2a/test", "hello", "ctx-1");
    var message = response.get("result").get("message");
    assertThat(message.get("role").asText()).isEqualTo("ROLE_AGENT");
    assertThat(message.get("contextId").asText()).isEqualTo("ctx-1");
    assertThat(messageText(response)).startsWith("echo: hello|context=ctx-1|session=");
  }

  @Test
  public void giveEndpointTheReferenceTaskIdsAndExtensions() {
    var body =
        """
        {
          "jsonrpc": "2.0",
          "id": 1,
          "method": "SendMessage",
          "params": {
            "message": {
              "messageId": "m1",
              "role": "ROLE_USER",
              "parts": [{"text": "references and extensions"}],
              "referenceTaskIds": ["t2", "t1"],
              "extensions": ["https://example.com/ext/b", "https://example.com/ext/a"]
            }
          }
        }
        """;

    var response = parse(post("/a2a/test", body, null));
    assertThat(messageText(response))
        .isEqualTo(
            "referenceTaskIds=t2,t1"
                + "|extensions=https://example.com/ext/b,https://example.com/ext/a");
  }

  @Test
  public void generateContextIdForFirstMessage() {
    var response = sendMessage("/a2a/test", "hello", null);
    var contextId = response.get("result").get("message").get("contextId").asText();
    assertThat(contextId).isNotEmpty();
    assertThat(messageText(response)).contains("|context=" + contextId + "|");
  }

  @Test
  public void giveAnonymousCallerANewSessionForEachRequest() {
    var first = messageText(sendMessage("/a2a/test", "hello", "ctx-1"));
    var second = messageText(sendMessage("/a2a/test", "hello", "ctx-1"));
    assertThat(first).endsWith("|caller=none");
    assertThat(first.split("\\|session=")[1]).isNotEqualTo(second.split("\\|session=")[1]);
  }

  @Test
  public void pollATaskToCompletion() {
    var started = sendMessage("/a2a/test", "task", "ctx-1").get("result").get("task");
    assertThat(started.get("contextId").asText()).isEqualTo("ctx-1");
    assertThat(started.get("status").get("state").asText()).isEqualTo("TASK_STATE_WORKING");
    assertThat(statusTimestamp(started)).isEqualTo(TestA2aEndpoint.STARTED_AT);

    var taskId = started.get("id").asText();
    var completed = getTask("/a2a/test", taskId).get("result");
    assertThat(completed.get("id").asText()).isEqualTo(taskId);
    assertThat(completed.get("status").get("state").asText()).isEqualTo("TASK_STATE_COMPLETED");
    assertThat(statusTimestamp(completed)).isEqualTo(TestA2aEndpoint.COMPLETED_AT);
    var artifact = completed.get("artifacts").get(0);
    assertThat(artifact.get("parts").get(0).get("text").asText()).isEqualTo("the result");
  }

  private static void assertTaskAndUpdates(List<JsonNode> events) {
    assertThat(events).hasSize(4);

    var task = events.get(0).get("task");
    assertThat(task.get("contextId").asText()).isEqualTo("ctx-1");
    assertThat(task.get("status").get("state").asText()).isEqualTo("TASK_STATE_WORKING");
    assertThat(statusTimestamp(task)).isEqualTo(TestA2aEndpoint.STARTED_AT);

    var halfDone = events.get(1).get("statusUpdate");
    assertThat(halfDone.get("taskId").asText()).isEqualTo(task.get("id").asText());
    assertThat(halfDone.get("status").get("state").asText()).isEqualTo("TASK_STATE_WORKING");
    assertThat(statusTimestamp(halfDone)).isEqualTo(TestA2aEndpoint.HALF_DONE_AT);

    var artifact = events.get(2).get("artifactUpdate").get("artifact");
    assertThat(artifact.get("parts").get(0).get("text").asText()).isEqualTo("the result");

    var completed = events.get(3).get("statusUpdate");
    assertThat(completed.get("status").get("state").asText()).isEqualTo("TASK_STATE_COMPLETED");
    assertThat(statusTimestamp(completed)).isEqualTo(TestA2aEndpoint.COMPLETED_AT);
  }

  @Test
  public void streamATaskToCompletion() {
    var request = messageRequest("SendStreamingMessage", "streamed task", "ctx-1");
    assertTaskAndUpdates(stream("/a2a/test", request));
  }

  @Test
  public void subscribeToARunningTask() {
    var started = sendMessage("/a2a/test", "streamed task", "ctx-1").get("result").get("task");
    var taskId = started.get("id").asText();

    var events = stream("/a2a/test", taskRequest("SubscribeToTask", taskId));
    assertThat(events.get(0).get("task").get("id").asText()).isEqualTo(taskId);
    assertTaskAndUpdates(events);
  }

  @Test
  public void rejectSubscriptionWhenEndpointHasNoTaskUpdates() {
    var response = parse(post("/", taskRequest("SubscribeToTask", "t1"), null));
    assertThat(response.get("error").get("code").asInt()).isEqualTo(-32004);
  }

  @Test
  public void answerUnknownTaskWithTaskNotFound() {
    var response = getTask("/a2a/test", "unknown");
    assertThat(response.get("error").get("code").asInt()).isEqualTo(-32001);
  }

  /** The id of a new task in the state INPUT_REQUIRED. */
  private String startQuestionTask(String contextId) {
    var task = sendMessage("/a2a/test", "question task", contextId).get("result").get("task");
    assertThat(task.get("contextId").asText()).isEqualTo(contextId);
    assertThat(task.get("status").get("state").asText()).isEqualTo("TASK_STATE_INPUT_REQUIRED");
    return task.get("id").asText();
  }

  private static void assertCompletedByReply(
      JsonNode task, String taskId, String contextId, String reply) {
    assertThat(task.get("id").asText()).isEqualTo(taskId);
    assertThat(task.get("contextId").asText()).isEqualTo(contextId);
    assertThat(task.get("status").get("state").asText()).isEqualTo("TASK_STATE_COMPLETED");

    var text = task.get("artifacts").get(0).get("parts").get(0).get("text").asText();
    assertThat(text)
        .isEqualTo(
            "reply=" + reply + "|message context=" + contextId + "|request context=" + contextId);
  }

  @Test
  public void continueATaskWithOnlyTheTaskId() {
    var taskId = startQuestionTask("ctx-1");

    var task = replyToTask("/a2a/test", "blue", taskId, null).get("result").get("task");
    assertCompletedByReply(task, taskId, "ctx-1", "blue");
    assertCompletedByReply(getTask("/a2a/test", taskId).get("result"), taskId, "ctx-1", "blue");
  }

  @Test
  public void continueATaskWithTheTaskIdAndItsContextId() {
    var taskId = startQuestionTask("ctx-1");

    var task = replyToTask("/a2a/test", "blue", taskId, "ctx-1").get("result").get("task");
    assertCompletedByReply(task, taskId, "ctx-1", "blue");
  }

  @Test
  public void continueATaskWithAStreamingMessage() {
    var taskId = startQuestionTask("ctx-1");

    var request = messageRequest("SendStreamingMessage", "blue", null, taskId);
    var events = stream("/a2a/test", request);
    assertThat(events).hasSize(1);
    assertCompletedByReply(events.get(0).get("task"), taskId, "ctx-1", "blue");
  }

  @Test
  public void rejectMessageWithAnotherContextIdThanTheTask() {
    var taskId = startQuestionTask("ctx-1");

    var response = replyToTask("/a2a/test", "blue", taskId, "ctx-2");
    assertThat(response.get("error").get("code").asInt()).isEqualTo(-32602);

    var task = getTask("/a2a/test", taskId).get("result");
    assertThat(task.get("contextId").asText()).isEqualTo("ctx-1");
    assertThat(task.get("status").get("state").asText()).isEqualTo("TASK_STATE_INPUT_REQUIRED");
    assertThat(statusTimestamp(task)).isEqualTo(TestA2aEndpoint.STARTED_AT);
    assertThat(task.get("artifacts")).isEmpty();
  }

  @Test
  public void rejectMessageForAnUnknownTask() {
    var response = replyToTask("/a2a/test", "blue", "unknown", null);
    assertThat(response.get("error").get("code").asInt()).isEqualTo(-32001);
  }

  @Test
  public void rejectMessageForACompletedTask() {
    var taskId = startQuestionTask("ctx-1");
    replyToTask("/a2a/test", "blue", taskId, null);

    var response = replyToTask("/a2a/test", "red", taskId, null);
    assertThat(response.get("error").get("code").asInt()).isEqualTo(-32004);
    assertCompletedByReply(getTask("/a2a/test", taskId).get("result"), taskId, "ctx-1", "blue");
  }

  @Test
  public void rejectMessageWithATaskIdWhenEndpointDoesNotReadTasks() {
    var response = replyToTask("/", "blue", "t1", null);
    assertThat(response.get("error").get("code").asInt()).isEqualTo(-32001);
  }

  @Test
  public void failToReadContextIdAndSessionIdInGetTask() {
    var task = getTask("/a2a/test", "request-context").get("result");
    var text = task.get("artifacts").get(0).get("parts").get(0).get("text").asText();
    assertThat(text)
        .isEqualTo("caller=none|context=IllegalStateException|session=IllegalStateException");
  }

  @Test
  public void hideFailureOfEndpoint() {
    var response = sendMessage("/a2a/test", "fail", null);
    assertThat(response.get("error").get("code").asInt()).isEqualTo(-32603);
    assertThat(response.get("error").get("message").asText()).doesNotContain("failed");
  }

  @Test
  public void rejectUnsupportedVersionWithJsonRpcError() throws Exception {
    var body =
        "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"SendMessage\",\"params\":{\"message\":"
            + "{\"messageId\":\"m1\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"hi\"}]}}}";
    var response =
        httpClient
            .POST("/a2a/test")
            .addHeader("A2A-Version", "0.3")
            .withRequestBody(ContentTypes.APPLICATION_JSON, body.getBytes(StandardCharsets.UTF_8))
            .invoke();
    assertThat(response.status()).isEqualTo(StatusCodes.OK);
    var node = mapper.readTree(response.body().utf8String());
    assertThat(node.get("id").asInt()).isEqualTo(3);
    assertThat(node.get("error").get("code").asInt()).isEqualTo(-32009);
    assertThat(node.get("error").get("data").get("supportedVersions").get(0).asText())
        .isEqualTo("1.0");
  }

  private static String bearerTokenWith(Map<String, ?> claims) throws Exception {
    // algorithm none, no signature validation is done
    var alg = Base64.getEncoder().encodeToString("{\"alg\": \"none\"}".getBytes());
    return "Bearer "
        + alg
        + "."
        + Base64.getEncoder().encodeToString(mapper.writeValueAsBytes(claims));
  }

  private String jwtMessageText(String subject, String contextId) throws Exception {
    var token = bearerTokenWith(Map.of("iss", "my-issuer-123", "sub", subject));
    return messageText(sendMessage("/a2a/jwt", "hello", contextId, token));
  }

  @Test
  public void giveIdentifiedCallerASessionScopedByCallerAndContext() throws Exception {
    var alice = jwtMessageText("alice", "ctx-1");
    assertThat(alice).startsWith("caller=jwt:my-issuer-123:alice|session=");
    assertThat(jwtMessageText("alice", "ctx-1")).isEqualTo(alice);
    assertThat(jwtMessageText("alice", "ctx-2")).isNotEqualTo(alice);
    assertThat(jwtMessageText("bob", "ctx-1")).isNotEqualTo(alice);
  }

  @Test
  public void rejectCallWithoutTokenWhenEndpointHasJwt() {
    var response =
        httpClient
            .POST("/a2a/jwt")
            .addHeader("A2A-Version", "1.0")
            .withRequestBody(ContentTypes.APPLICATION_JSON, "{}".getBytes(StandardCharsets.UTF_8))
            .invoke();
    assertThat(response.status().isFailure()).isTrue();
  }
}
