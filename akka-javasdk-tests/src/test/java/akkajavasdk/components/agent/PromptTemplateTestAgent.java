/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import akka.javasdk.agent.Agent;
import akka.javasdk.annotations.Component;
import java.util.List;

/** Replies with a system message from a prompt template, with or without arguments. */
@Component(id = "prompt-template-test-agent")
public class PromptTemplateTestAgent extends Agent {

  public record Request(String templateId, List<String> args) {}

  public Effect<String> ask(Request request) {
    var builder =
        request.args().isEmpty()
            ? effects().systemMessageFromTemplate(request.templateId())
            : effects().systemMessageFromTemplate(request.templateId(), request.args().toArray());
    return builder.userMessage("hello").thenReply();
  }
}
