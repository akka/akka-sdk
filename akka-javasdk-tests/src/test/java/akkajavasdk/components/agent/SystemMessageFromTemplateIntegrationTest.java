/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent;

import static akkajavasdk.components.agent.RequestRecordingModelProvider.messagesOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import akka.javasdk.agent.PromptTemplate;
import akka.javasdk.testkit.TestKit;
import akka.javasdk.testkit.TestKitSupport;
import akka.javasdk.testkit.TestModelProvider;
import akka.stream.javadsl.Sink;
import akkajavasdk.Junit5LogCapturing;
import dev.langchain4j.data.message.SystemMessage;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Covers the system message that the model receives from {@code systemMessageFromTemplate}. */
@ExtendWith(Junit5LogCapturing.class)
public class SystemMessageFromTemplateIntegrationTest extends TestKitSupport {

  private static final String TEMPLATE_WITH_PERCENT =
      "Answer with 100% honesty. Write %s and %% as they are.";

  private final TestModelProvider model = new TestModelProvider();
  private final RequestRecordingModelProvider modelRequests =
      new RequestRecordingModelProvider(model);

  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT
        .withModelProvider(PromptTemplateTestAgent.class, modelRequests)
        .withModelProvider(PromptTemplateStreamingTestAgent.class, modelRequests);
  }

  @AfterEach
  public void afterEach() {
    model.reset();
    modelRequests.reset();
  }

  @Test
  public void shouldFormatTheTemplateWithOneArgument() {
    model.fixedResponse("ok");
    var templateId = storeTemplate("Answer in %s.");

    askRequestAgent(templateId, Optional.of(List.of("French")));

    assertSystemMessage("Answer in French.");
  }

  @Test
  public void shouldFormatTheTemplateWithTwoArguments() {
    model.fixedResponse("ok");
    var templateId = storeTemplate("Answer in %s, in at most %s words.");

    askRequestAgent(templateId, Optional.of(List.of("French", "ten")));

    assertSystemMessage("Answer in French, in at most ten words.");
  }

  @Test
  public void shouldFormatTheTemplateWithTwoArgumentsForAStreamingAgent() throws Exception {
    model.fixedResponse("ok");
    var templateId = storeTemplate("Answer in %s, in at most %s words.");

    askStreamingAgent(templateId, Optional.of(List.of("French", "ten")));

    assertSystemMessage("Answer in French, in at most ten words.");
  }

  @Test
  public void shouldUseTheTemplateAsWrittenWithoutArguments() {
    model.fixedResponse("ok");
    var templateId = storeTemplate(TEMPLATE_WITH_PERCENT);

    askRequestAgent(templateId, Optional.empty());

    assertSystemMessage(TEMPLATE_WITH_PERCENT);
  }

  @Test
  public void shouldUseTheTemplateAsWrittenWithoutArgumentsForAStreamingAgent() throws Exception {
    model.fixedResponse("ok");
    var templateId = storeTemplate(TEMPLATE_WITH_PERCENT);

    askStreamingAgent(templateId, Optional.empty());

    assertSystemMessage(TEMPLATE_WITH_PERCENT);
  }

  @Test
  public void shouldUseTheTemplateAsWrittenWithAnEmptyArgumentArray() {
    model.fixedResponse("ok");
    var templateId = storeTemplate(TEMPLATE_WITH_PERCENT);

    askRequestAgent(templateId, Optional.of(List.of()));

    assertSystemMessage(TEMPLATE_WITH_PERCENT);
  }

  @Test
  public void shouldRejectANullArgumentArray() {
    var requestAgent = new PromptTemplateTestAgent();
    assertThatThrownBy(
            () -> requestAgent.effects().systemMessageFromTemplate("prompt", (Object[]) null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("args must not be null");

    var streamingAgent = new PromptTemplateStreamingTestAgent();
    assertThatThrownBy(
            () ->
                streamingAgent.streamEffects().systemMessageFromTemplate("prompt", (Object[]) null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("args must not be null");
  }

  private String storeTemplate(String template) {
    var templateId = "prompt-" + UUID.randomUUID();
    componentClient.forEventSourcedEntity(templateId).method(PromptTemplate::init).invoke(template);
    return templateId;
  }

  private void askRequestAgent(String templateId, Optional<List<String>> args) {
    componentClient
        .forAgent()
        .inSession(UUID.randomUUID().toString())
        .method(PromptTemplateTestAgent::ask)
        .invoke(new PromptTemplateTestAgent.Request(templateId, args));
  }

  private void askStreamingAgent(String templateId, Optional<List<String>> args) throws Exception {
    componentClient
        .forAgent()
        .inSession(UUID.randomUUID().toString())
        .tokenStream(PromptTemplateStreamingTestAgent::ask)
        .source(new PromptTemplateTestAgent.Request(templateId, args))
        .runWith(Sink.seq(), testKit.getMaterializer())
        .toCompletableFuture()
        .get(10, TimeUnit.SECONDS);
  }

  private void assertSystemMessage(String expected) {
    var systemMessages = messagesOf(modelRequests.lastRequest(), SystemMessage.class);
    assertThat(systemMessages).hasSize(1);
    assertThat(systemMessages.getFirst().text()).isEqualTo(expected);
  }
}
