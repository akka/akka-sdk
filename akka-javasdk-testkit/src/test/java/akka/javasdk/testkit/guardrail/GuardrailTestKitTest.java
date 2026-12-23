/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit.guardrail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import akka.javasdk.agent.AgentResponseGuardrail;
import akka.javasdk.agent.Decision;
import akka.javasdk.agent.Guardrail.Message;
import akka.javasdk.agent.Guardrail.PriorDecision;
import akka.javasdk.agent.GuardrailContext;
import akka.javasdk.agent.MessageContent;
import akka.javasdk.agent.ModelCallGuardrail;
import akka.javasdk.agent.ToolCallGuardrail;
import akka.javasdk.testkit.GuardrailTestKit;
import com.typesafe.config.ConfigFactory;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

public class GuardrailTestKitTest {

  /** Denies the model call when a guardrail of the configured category denied earlier. */
  public static class CategoryDenyGuard implements ModelCallGuardrail {
    private final String category;

    public CategoryDenyGuard(GuardrailContext context) {
      this.category = context.config().getString("category");
    }

    @Override
    public Decision decide(CallContext ctx) {
      boolean denied =
          ctx.priorDecisions().stream()
              .anyMatch(
                  prior ->
                      prior.category().equals(category)
                          && prior.decision() instanceof Decision.Deny);
      return denied ? new Decision.Deny("earlier " + category + " deny") : new Decision.Allow("");
    }
  }

  /** Denies a call to a tool on a remote MCP server. */
  public static class NoMcpGuard implements ToolCallGuardrail {
    @Override
    public Decision decide(CallContext ctx) {
      return ctx.origin() instanceof ToolOrigin.RemoteMcp
          ? new Decision.Deny("MCP tool " + ctx.toolName())
          : new Decision.Allow("");
    }
  }

  /** Denies a reply that contains the configured word. */
  public static class WordGuard implements AgentResponseGuardrail {
    private final String word;

    public WordGuard(GuardrailContext context) {
      this.word = context.config().getString("word");
    }

    @Override
    public Decision decide(CallContext ctx) {
      return ctx.reply().text().contains(word)
          ? new Decision.Deny("contains " + word)
          : new Decision.Allow("");
    }
  }

  private static Message user(String text) {
    return new Message.UserMessage(List.of(new MessageContent.TextMessageContent(text)));
  }

  private static PriorDecision deny(String name, String category) {
    return new PriorDecision(
        name,
        category,
        PriorDecision.Boundary.BEFORE_MODEL_CALL,
        new Decision.Deny("bad"),
        true,
        Optional.empty());
  }

  @Test
  public void buildsAGuardrailContext() {
    var context = GuardrailTestKit.guardrailContext("my-guard", ConfigFactory.parseString("a = 1"));

    assertEquals("my-guard", context.name());
    assertEquals(1, context.config().getInt("a"));
    assertThrows(UnsupportedOperationException.class, context::classifierClient);
    assertTrue(GuardrailTestKit.guardrailContext("my-guard").config().isEmpty());
  }

  @Test
  public void decidesAModelCallFromThePriorDecisions() {
    var guard =
        new CategoryDenyGuard(
            GuardrailTestKit.guardrailContext(
                "category-deny", ConfigFactory.parseString("category = TOXIC")));

    var allowed = GuardrailTestKit.modelCall().withPriorDecisions(List.of(deny("pii", "PII")));
    assertInstanceOf(Decision.Allow.class, guard.decide(allowed.build()));

    var denied = allowed.withPriorDecisions(List.of(deny("profanity", "TOXIC")));
    assertInstanceOf(Decision.Deny.class, guard.decide(denied.build()));
  }

  @Test
  public void givesTheModelCallDefaults() {
    var ctx = GuardrailTestKit.modelCall().build();

    assertEquals(GuardrailTestKit.DEFAULT_AGENT_ID, ctx.agentId());
    assertEquals(GuardrailTestKit.DEFAULT_SESSION_ID, ctx.sessionId());
    assertEquals(GuardrailTestKit.DEFAULT_MODEL_NAME, ctx.modelName());
    assertEquals("", ctx.systemMessage());
    assertTrue(ctx.messages().isEmpty());
    assertTrue(ctx.newMessages().isEmpty());
    assertTrue(ctx.priorDecisions().isEmpty());
  }

  @Test
  public void givesTheMessagesAfterTheLastAiMessageAsNewMessages() {
    var request = new Message.AiMessage.ToolCallRequest("call-1", "search", "{}");
    var toolResult =
        new Message.ToolCallResponse(
            "call-1", "search", List.of(new MessageContent.TextMessageContent("result")));
    List<Message> messages =
        List.of(user("hi"), new Message.AiMessage("", List.of(request)), toolResult);

    var ctx = GuardrailTestKit.modelCall().withMessages(messages).build();

    assertEquals(messages, ctx.messages());
    assertEquals(List.of(toolResult), ctx.newMessages());

    var firstCall = GuardrailTestKit.modelCall().withMessages(List.of(user("hi"))).build();
    assertEquals(List.of(user("hi")), firstCall.newMessages());
  }

  @Test
  public void givesUnmodifiableLists() {
    var ctx =
        GuardrailTestKit.modelCall()
            .withMessages(List.of(user("hi")))
            .withPriorDecisions(List.of(deny("pii", "PII")))
            .build();

    assertThrows(UnsupportedOperationException.class, () -> ctx.messages().add(user("x")));
    assertThrows(UnsupportedOperationException.class, () -> ctx.newMessages().add(user("x")));
    assertThrows(
        UnsupportedOperationException.class, () -> ctx.priorDecisions().add(deny("x", "X")));
  }

  @Test
  public void decidesAToolCall() {
    var guard = new NoMcpGuard();
    var call = GuardrailTestKit.toolCall("search", "{\"q\":\"akka\"}");

    var functionTool = call.build();
    assertEquals("search", functionTool.toolName());
    assertEquals("{\"q\":\"akka\"}", functionTool.arguments());
    assertEquals("", functionTool.toolCallId());
    assertInstanceOf(ToolCallGuardrail.ToolOrigin.FunctionTool.class, functionTool.origin());
    assertInstanceOf(Decision.Allow.class, guard.decide(functionTool));

    var mcpTool =
        call.withToolCallId("call-1")
            .withOrigin(new ToolCallGuardrail.ToolOrigin.RemoteMcp("http://mcp-service/mcp"))
            .build();
    assertEquals("call-1", mcpTool.toolCallId());
    assertInstanceOf(Decision.Deny.class, guard.decide(mcpTool));
  }

  @Test
  public void decidesAnAgentResponse() {
    var guard =
        new WordGuard(
            GuardrailTestKit.guardrailContext("word", ConfigFactory.parseString("word = secret")));

    var ctx = GuardrailTestKit.agentResponse("the secret is out").withModelName("gpt").build();

    assertEquals("the secret is out", ctx.reply().text());
    assertEquals("gpt", ctx.modelName());
    assertInstanceOf(Decision.Deny.class, guard.decide(ctx));
    assertInstanceOf(
        Decision.Allow.class, guard.decide(GuardrailTestKit.agentResponse("hello").build()));
  }

  @Test
  public void rejectsNulls() {
    assertThrows(NullPointerException.class, () -> GuardrailTestKit.guardrailContext(null));
    assertThrows(NullPointerException.class, () -> GuardrailTestKit.toolCall("search", null));
    assertThrows(NullPointerException.class, () -> GuardrailTestKit.modelCall().withMessages(null));
  }
}
