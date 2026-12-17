/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import akka.javasdk.agent.Agent;
import akka.javasdk.annotations.Component;
import java.util.List;
import java.util.Optional;

/** Replies with a system message from a prompt template, with or without arguments. */
@Component(id = "prompt-template-test-agent")
public class PromptTemplateTestAgent extends Agent {

  /**
   * Without {@code args}, the agent calls the overload without arguments. With {@code args}, also
   * an empty list, it calls the overload with arguments.
   */
  public record Request(String templateId, Optional<List<String>> args) {}

  public Effect<String> ask(Request request) {
    var builder =
        request.args().isPresent()
            ? effects()
                .systemMessageFromTemplate(request.templateId(), request.args().get().toArray())
            : effects().systemMessageFromTemplate(request.templateId());
    return builder.userMessage("hello").thenReply();
  }
}
