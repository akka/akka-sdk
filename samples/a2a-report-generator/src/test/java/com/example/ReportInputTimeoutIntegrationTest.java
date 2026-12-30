package com.example;

import static org.assertj.core.api.Assertions.assertThat;

import akka.javasdk.testkit.TestKit;
import org.junit.jupiter.api.Test;

public class ReportInputTimeoutIntegrationTest extends ReportA2aIntegrationTestSupport {

  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT.withAdditionalConfig(
      """
      report.question-after = 1
      report.input-timeout = 3s
      report.update-delay = 1s
      """
    );
  }

  @Test
  public void failTheTaskWithoutAnAnswer() throws Exception {
    var events = stream(messageRequest("SendStreamingMessage", "Long report: solar"));
    var taskId = events.getFirst().get("task").get("id").asText();

    var waitingEvents = stream(taskRequest("SubscribeToTask", taskId));

    var waiting = waitingEvents.getFirst().get("task");
    assertThat(taskState(waiting)).isEqualTo("TASK_STATE_INPUT_REQUIRED");
    assertThat(statusText(waiting)).isEqualTo(QUESTION);

    var failed = waitingEvents.getLast().get("statusUpdate");
    assertThat(taskState(failed)).isEqualTo("TASK_STATE_FAILED");
    assertThat(statusText(failed)).isEqualTo("No input received.");

    assertSameStatus(getTask(taskId).get("result"), failed);

    var answer = post(replyRequest("SendMessage", taskId, "costs"));
    assertThat(answer.get("error").get("code").asInt()).isEqualTo(-32004);
  }
}
