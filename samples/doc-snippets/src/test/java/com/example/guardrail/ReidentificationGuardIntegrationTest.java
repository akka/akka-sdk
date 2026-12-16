package com.example.guardrail;

import static org.assertj.core.api.Assertions.assertThat;

import akka.javasdk.agent.Decision;
import akka.javasdk.agent.Guardrail.Message;
import akka.javasdk.agent.Guardrail.PriorDecision;
import akka.javasdk.agent.MessageContent;
import akka.javasdk.testkit.GuardrailTestKit;
import akka.javasdk.testkit.TestKit;
import akka.javasdk.testkit.TestKitSupport;
import com.typesafe.config.ConfigFactory;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

public class ReidentificationGuardIntegrationTest extends TestKitSupport {

  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT.withAdditionalConfig(
      """
      akka.javasdk.agent.classifiers.patient-data {
        class = "com.example.guardrail.PatientDataClassifier"
      }
      """
    );
  }

  @Test
  public void deniesWhenTheToolResultsIdentifyAPatient() {
    // tag::test[]
    var guard = new ReidentificationGuard(
      GuardrailTestKit.guardrailContext(
        "reidentification guard",
        ConfigFactory.parseString("classifier = patient-data"),
        getClassifierClient()
      )
    ); // <1>

    var firstCall = GuardrailTestKit.modelCall()
      .withMessages(List.of(user("Summarize the record of Jane Doe.")))
      .build();
    var firstDecision = guard.decide(firstCall); // <2>
    assertThat(firstDecision).isEqualTo(new Decision.Allow("identity"));

    var prior = new PriorDecision(
      "reidentification guard",
      "PII",
      PriorDecision.Boundary.BEFORE_MODEL_CALL,
      firstDecision,
      false,
      Optional.empty()
    ); // <3>
    var secondCall = GuardrailTestKit.modelCall()
      .withMessages(
        List.of(user("Summarize the record of Jane Doe."), recordRequest(), recordResult())
      )
      .withPriorDecisions(List.of(prior))
      .build();

    assertThat(guard.decide(secondCall)).isInstanceOf(Decision.Deny.class); // <4>
    // end::test[]
  }

  private static Message user(String text) {
    return new Message.UserMessage(List.of(new MessageContent.TextMessageContent(text)));
  }

  private static Message recordRequest() {
    return new Message.AiMessage(
      "",
      List.of(new Message.AiMessage.ToolCallRequest("call-1", "getRecord", "{}"))
    );
  }

  private static Message recordResult() {
    return new Message.ToolCallResponse(
      "call-1",
      "getRecord",
      List.of(new MessageContent.TextMessageContent("diagnosis: diabetes"))
    );
  }
}
