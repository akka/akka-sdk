/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import akka.javasdk.agent.Agent;
import akka.javasdk.annotations.Component;

/** Streams a reply with a system message from a prompt template, with or without arguments. */
@Component(id = "prompt-template-streaming-test-agent")
public class PromptTemplateStreamingTestAgent extends Agent {

  public StreamEffect ask(PromptTemplateTestAgent.Request request) {
    var builder =
        request.args().isEmpty()
            ? streamEffects().systemMessageFromTemplate(request.templateId())
            : streamEffects()
                .systemMessageFromTemplate(request.templateId(), request.args().toArray());
    return builder.userMessage("hello").thenReply();
  }
}
