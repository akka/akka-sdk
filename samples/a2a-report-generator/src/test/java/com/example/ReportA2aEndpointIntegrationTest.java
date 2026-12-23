package com.example;

import static org.assertj.core.api.Assertions.assertThat;

import akka.http.javadsl.model.ContentTypes;
import akka.http.javadsl.model.StatusCodes;
import akka.javasdk.testkit.TestKitSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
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
  public void answerBlankTopicWithAPromptForATopic() throws Exception {
    var reply = sendMessage(
      """
      {
        "messageId": "m1",
        "role": "ROLE_USER",
        "parts": [{ "text": " " }]
      }
      """
    );

    assertThat(replyText(reply)).isEqualTo("Send the topic of the report.");
  }

  @Test
  public void answerTopicWithAReport() throws Exception {
    var reply = sendMessage(
      """
      {
        "messageId": "m1",
        "role": "ROLE_USER",
        "parts": [{ "text": "solar" }]
      }
      """
    );

    assertThat(replyText(reply)).isEqualTo("Report: solar\n\nThis report has no findings.");
  }

  @Test
  public void generateContextIdForFirstMessage() throws Exception {
    var reply = sendMessage(
      """
      {
        "messageId": "m1",
        "role": "ROLE_USER",
        "parts": [{ "text": "solar" }]
      }
      """
    );

    assertThat(reply.get("contextId").asText()).isNotEmpty();
  }

  @Test
  public void keepContextIdOfTheCaller() throws Exception {
    var reply = sendMessage(
      """
      {
        "messageId": "m1",
        "contextId": "ctx-1",
        "role": "ROLE_USER",
        "parts": [{ "text": "solar" }]
      }
      """
    );

    assertThat(reply.get("contextId").asText()).isEqualTo("ctx-1");
  }

  /** Returns the message in the response. */
  private JsonNode sendMessage(String message) throws Exception {
    var body =
      """
      {
        "jsonrpc": "2.0",
        "id": 1,
        "method": "SendMessage",
        "params": { "message": %s }
      }
      """.formatted(message);

    var response = httpClient
      .POST("/a2a/report")
      .addHeader("A2A-Version", "1.0")
      .withRequestBody(ContentTypes.APPLICATION_JSON, body.getBytes(StandardCharsets.UTF_8))
      .invoke();
    assertThat(response.status()).isEqualTo(StatusCodes.OK);

    return mapper.readTree(response.body().utf8String()).get("result").get("message");
  }

  private static String replyText(JsonNode reply) {
    return reply.get("parts").get(0).get("text").asText();
  }
}
