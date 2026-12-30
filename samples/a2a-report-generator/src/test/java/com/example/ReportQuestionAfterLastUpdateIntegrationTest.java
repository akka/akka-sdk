package com.example;

import static org.assertj.core.api.Assertions.assertThat;

import akka.javasdk.testkit.TestKit;
import org.junit.jupiter.api.Test;

public class ReportQuestionAfterLastUpdateIntegrationTest
  extends ReportA2aIntegrationTestSupport {

  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT.withAdditionalConfig(
      """
      report.long-updates = 3
      report.question-after = 3
      report.update-delay = 1s
      """
    );
  }

  @Test
  public void completeTheReportWithoutProgressAfterTheAnswer() throws Exception {
    var events = stream(messageRequest("SendStreamingMessage", "Long report: solar"));
    var taskId = events.getFirst().get("task").get("id").asText();

    var question = events.getLast().get("statusUpdate");
    assertThat(taskState(question)).isEqualTo("TASK_STATE_INPUT_REQUIRED");
    assertThat(statusText(question)).isEqualTo(QUESTION);

    var lastProgress = events.get(events.size() - 2).get("statusUpdate");
    assertThat(taskState(lastProgress)).isEqualTo("TASK_STATE_WORKING");
    assertThat(statusText(lastProgress)).isEqualTo("Finished part 3 of 3.");

    var eventsAfterAnswer = stream(replyRequest("SendStreamingMessage", taskId, "costs"));

    var continued = eventsAfterAnswer.getFirst().get("task");
    assertThat(taskState(continued)).isEqualTo("TASK_STATE_WORKING");
    assertThat(statusText(continued)).isEqualTo("Continuing the report with your input.");

    var statesAfterAnswer = eventsAfterAnswer
      .stream()
      .filter(event -> event.has("statusUpdate"))
      .map(event -> taskState(event.get("statusUpdate")))
      .toList();
    assertThat(statesAfterAnswer).containsExactly("TASK_STATE_COMPLETED");

    var completed = getTask(taskId).get("result");
    assertThat(taskState(completed)).isEqualTo("TASK_STATE_COMPLETED");
    assertThat(partText(completed.get("artifacts").get(0))).startsWith(
      "Report: solar\nFocus: costs\n"
    );
  }
}
