package com.example.guardrail;

// tag::prior-decisions[]
import akka.javasdk.agent.ClassifierClient;
import akka.javasdk.agent.Decision;
import akka.javasdk.agent.Guardrail.Message;
import akka.javasdk.agent.GuardrailContext;
import akka.javasdk.agent.MessageContent;
import akka.javasdk.agent.ModelCallGuardrail;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

public class ReidentificationGuard implements ModelCallGuardrail {

  private final String name;
  private final String classifierName;
  private final ClassifierClient classifierClient;

  public ReidentificationGuard(GuardrailContext context) {
    this.name = context.name();
    this.classifierName = context.config().getString("classifier"); // <1>
    this.classifierClient = context.classifierClient();
  }

  @Override
  public Decision decide(CallContext ctx) {
    var labels = new TreeSet<String>();

    for (var prior : ctx.priorDecisions()) { // <2>
      if (
        prior.name().equals(name) &&
        prior.decision() instanceof Decision.Allow allow &&
        !allow.reason().isEmpty()
      ) {
        labels.addAll(List.of(allow.reason().split(",")));
      }
    }

    for (var message : ctx.newMessages()) { // <3>
      for (var content : contentsOf(message)) {
        if (content instanceof MessageContent.TextMessageContent text) {
          classifierClient
            .classifyWithResult(classifierName, text.text())
            .classification()
            .label()
            .ifPresent(labels::add);
        }
      }
    }

    if (labels.containsAll(Set.of("identity", "diagnosis"))) {
      return new Decision.Deny("The combined data identifies a patient."); // <4>
    }
    return new Decision.Allow(String.join(",", labels)); // <5>
  }

  private static List<MessageContent> contentsOf(Message message) {
    return switch (message) {
      case Message.UserMessage user -> user.contents();
      case Message.ToolCallResponse result -> result.contents();
      case Message.AiMessage reply -> List.of();
    };
  }
}
// end::prior-decisions[]
