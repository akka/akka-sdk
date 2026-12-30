/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk;

import static akkajavasdk.components.a2a.TestA2aEndpoint.COMPLETED_AT;
import static akkajavasdk.components.a2a.TestA2aEndpoint.HALF_DONE_AT;
import static akkajavasdk.components.a2a.TestA2aEndpoint.STARTED_AT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import akka.javasdk.Principal;
import akka.javasdk.a2a.A2aPart;
import akka.javasdk.a2a.A2aTask;
import akka.javasdk.a2a.A2aTaskUpdate;
import akka.javasdk.testkit.A2aClientException;
import akka.javasdk.testkit.A2aEndpointClient;
import akka.javasdk.testkit.TestKitSupport;
import akkajavasdk.components.a2a.JwtA2aEndpoint;
import akkajavasdk.components.a2a.RootA2aEndpoint;
import akkajavasdk.components.a2a.SecuredA2aEndpoint;
import akkajavasdk.components.a2a.TestA2aEndpoint;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(Junit5LogCapturing.class)
public class A2aEndpointClientTest extends TestKitSupport {

  private A2aEndpointClient a2a() {
    return testKit.getA2aEndpointClient(TestA2aEndpoint.class);
  }

  private A2aEndpointClient root() {
    return testKit.getA2aEndpointClient(RootA2aEndpoint.class);
  }

  private A2aEndpointClient secured() {
    return secured(Principal.localService("allowed-service"));
  }

  private A2aEndpointClient secured(Principal principal) {
    return testKit.getA2aEndpointClient(SecuredA2aEndpoint.class, principal);
  }

  @Test
  public void agentCard() {
    var card = a2a().agentCard();
    assertThat(card.name()).isEqualTo("Test agent");
    assertThat(card.description()).isEqualTo("An agent for the tests");
    assertThat(card.version()).isEqualTo("1.2.3");
    assertThat(card.provider())
        .contains(new A2aEndpointClient.Provider("Example Inc", "https://example.com"));
    assertThat(card.url()).endsWith("/a2a/test");
    assertThat(card.streaming()).isTrue();
    assertThat(card.skills())
        .containsExactly(
            new A2aEndpointClient.Skill(
                "echo",
                "Echo",
                "Echoes the text of the message",
                List.of("test"),
                List.of("Say hello")));

    // the path of this endpoint has no leading slash and has a trailing slash
    assertThat(secured().agentCard().url()).endsWith("/a2a/secured");

    var rootCard = root().agentCard();
    assertThat(rootCard.name()).isEqualTo("Root agent");
    assertThat(rootCard.provider()).isEmpty();
    assertThat(rootCard.streaming()).isFalse();
    assertThat(rootCard.skills()).isEmpty();
  }

  @Test
  public void sendMessages() {
    var first = a2a().sendMessage("hello");
    assertThat(first.contextId()).isNotEmpty();
    assertThat(first.text()).startsWith("echo: hello|context=" + first.contextId() + "|");
    assertThat(first.updates()).isEmpty();
    assertThatThrownBy(first::task).isInstanceOf(IllegalStateException.class);

    var second = a2a().sendMessage(A2aEndpointClient.Message.text("again").withContextId("ctx-1"));
    assertThat(second.contextId()).isEqualTo("ctx-1");
    assertThat(second.text()).startsWith("echo: again|context=ctx-1|");

    assertThat(root().sendMessage("hello").text()).isEqualTo("root: hello");
  }

  @Test
  public void partsAndMetadata() {
    var parts =
        new A2aPart[] {
          A2aPart.text("a text"),
          A2aPart.data(Map.of("amount", 12, "tags", List.of("a", "b"), "paid", true)),
          A2aPart.url("https://example.com/claim.pdf")
              .withMediaType("application/pdf")
              .withFilename("claim.pdf"),
          A2aPart.raw("aGVsbG8=").withMetadata(Map.of("page", 1))
        };
    var message = A2aEndpointClient.Message.of(parts).withMetadata(Map.of("source", "test"));

    var reply = secured().sendMessage(message);
    var answer = reply.message();

    assertThat(answer.parts()).containsExactly(parts);
    assertThat(answer.metadata()).isEqualTo(Map.of("source", "test"));

    var twoTexts =
        A2aEndpointClient.Message.of(
            A2aPart.text("first"), A2aPart.data(1), A2aPart.text("second"));
    assertThat(secured().sendMessage(twoTexts).text()).isEqualTo("first\nsecond");
  }

  @Test
  public void tasks() {
    var started = a2a().sendMessage(A2aEndpointClient.Message.text("task").withContextId("ctx-1"));
    assertThat(started.task())
        .isEqualTo(A2aTask.of(started.task().taskId(), "ctx-1", workingStatus()));
    assertThatThrownBy(started::message).isInstanceOf(IllegalStateException.class);

    assertThat(a2a().getTask(started.task().taskId()))
        .isEqualTo(
            A2aTask.of(started.task().taskId(), "ctx-1", completedStatus())
                .withArtifacts(List.of(resultArtifact())));
  }

  @Test
  public void continueATask() {
    var question = a2a().sendMessage("question task").task();
    assertThat(question.status().state()).isEqualTo(A2aTask.State.INPUT_REQUIRED);

    var reply =
        a2a().sendMessage(A2aEndpointClient.Message.text("blue").withTaskId(question.taskId()));

    assertThat(reply.contextId()).isEqualTo(question.contextId());
    assertThat(reply.task().status().state()).isEqualTo(A2aTask.State.COMPLETED);
  }

  @Test
  public void streaming() {
    var message = A2aEndpointClient.Message.text("streamed task").withContextId("ctx-1");
    var reply = a2a().sendStreamingMessage(message);
    var taskId = reply.task().taskId();

    assertThat(reply.contextId()).isEqualTo("ctx-1");
    assertThat(reply.task()).isEqualTo(A2aTask.of(taskId, "ctx-1", workingStatus()));
    assertThat(reply.updates()).isEqualTo(updates());

    var subscribed = a2a().subscribeToTask(taskId);
    assertThat(subscribed.task()).isEqualTo(reply.task());
    assertThat(subscribed.updates()).isEqualTo(updates());
  }

  @Test
  public void streamingMessageAnswer() {
    var reply = a2a().sendStreamingMessage("hello");
    assertThat(reply.text()).startsWith("echo: hello|context=" + reply.contextId() + "|");
    assertThat(reply.updates()).isEmpty();
  }

  @Test
  public void chunkedArtifactAndMetadataOfUpdates() {
    var updates = secured().subscribeToTask("chunked").updates();

    assertThat(updates)
        .containsExactly(
            SecuredA2aEndpoint.chunk("first", false, false),
            SecuredA2aEndpoint.chunk("second", true, false),
            SecuredA2aEndpoint.chunk("third", true, true),
            new A2aTaskUpdate.StatusUpdate(
                new A2aTask.Status(
                    A2aTask.State.COMPLETED, List.of(), SecuredA2aEndpoint.CANCELED_AT),
                Map.of("step", "done")));
  }

  @Test
  public void errorInAStream() {
    assertA2aError(() -> secured().subscribeToTask("broken"), 200, OptionalInt.of(-32603));
  }

  @Test
  public void cancelTask() {
    var canceled = secured().cancelTask("cancelable");
    assertThat(canceled.status().state()).isEqualTo(A2aTask.State.CANCELED);
    assertThat(canceled.status().timestamp()).isEqualTo(SecuredA2aEndpoint.CANCELED_AT);
    assertThat(canceled.metadata()).isEqualTo(Map.of("priority", "high"));
  }

  @Test
  public void errors() {
    assertA2aError(() -> a2a().getTask("unknown"), 200, OptionalInt.of(-32001));
    assertA2aError(() -> secured().cancelTask("unknown"), 200, OptionalInt.of(-32001));
    assertA2aError(() -> a2a().subscribeToTask("unknown"), 200, OptionalInt.of(-32001));
    assertA2aError(() -> root().subscribeToTask("unknown"), 200, OptionalInt.of(-32004));
    assertA2aError(() -> root().sendStreamingMessage("hello"), 200, OptionalInt.of(-32004));
    assertA2aError(() -> a2a().sendMessage("fail"), 200, OptionalInt.of(-32603));
    assertA2aError(() -> a2a().sendStreamingMessage("fail"), 200, OptionalInt.of(-32603));
  }

  @Test
  public void subscribeToAFinishedTask() {
    var taskId = a2a().sendMessage("question task").task().taskId();
    a2a().sendMessage(A2aEndpointClient.Message.text("blue").withTaskId(taskId));

    assertA2aError(() -> a2a().subscribeToTask(taskId), 200, OptionalInt.of(-32004));
  }

  @Test
  public void unknownContentCannotBeSent() {
    var message = A2aEndpointClient.Message.of(A2aPart.of(new A2aPart.Content.Unknown("video")));
    assertThatThrownBy(() -> a2a().sendMessage(message))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void aclByPrincipal() {
    assertThat(secured().sendMessage("hello").text()).isEqualTo("hello");
    // the service itself passes an ACL that only allows another service
    assertThat(secured(Principal.SELF).sendMessage("hello").text()).isEqualTo("hello");
    assertA2aError(
        () -> secured(Principal.localService("other-service")).sendMessage("hello"),
        403,
        OptionalInt.empty());
    assertA2aError(() -> secured(Principal.INTERNET).agentCard(), 403, OptionalInt.empty());
    assertA2aError(
        () -> testKit.getA2aEndpointClient(SecuredA2aEndpoint.class).sendStreamingMessage("hello"),
        403,
        OptionalInt.empty());
    assertThatThrownBy(() -> secured(Principal.INTERNET).sendStreamingMessage("hello"))
        .hasMessageContaining("HTTP status 403");
  }

  @Test
  public void headers() {
    var client = secured();
    var withHeader = client.withHeader("X-Test", "first").withHeader("x-test", "second");

    assertThat(withHeader.sendMessage("header").text()).isEqualTo("second");
    assertThat(client.sendMessage("header").text()).isEqualTo("none");
    assertThat(client.sendMessage("version").text()).isEqualTo("1.0");
    // replaces the protocol version of the client
    assertA2aError(
        () -> client.withHeader("A2A-Version", "0.3").sendMessage("hello"),
        200,
        OptionalInt.of(-32009));
  }

  @Test
  public void jwt() {
    var client = testKit.getA2aEndpointClient(JwtA2aEndpoint.class);
    var token =
        "Bearer "
            + encode("{\"alg\":\"none\"}")
            + "."
            + encode("{\"iss\":\"my-issuer-123\",\"sub\":\"alice\"}");

    var authorized = client.withHeader("Authorization", token);
    assertThat(authorized.agentCard().name()).isEqualTo("JWT agent");
    assertThat(authorized.sendMessage("hello").text())
        .startsWith("caller=jwt:my-issuer-123:alice|");
    var rejected =
        catchThrowableOfType(A2aClientException.class, () -> client.sendMessage("hello"));
    assertThat(rejected.httpStatus()).isEqualTo(400);
  }

  @Test
  public void notAnA2aEndpoint() {
    assertThatThrownBy(() -> testKit.getA2aEndpointClient(String.class))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("@A2aEndpoint");
  }

  private static A2aTask.Status workingStatus() {
    return new A2aTask.Status(
        A2aTask.State.WORKING, List.of(A2aPart.text("working on it")), STARTED_AT);
  }

  private static A2aTask.Status completedStatus() {
    return new A2aTask.Status(A2aTask.State.COMPLETED, List.of(), COMPLETED_AT);
  }

  private static A2aTask.Artifact resultArtifact() {
    return new A2aTask.Artifact("a1", Optional.of("result"), List.of(A2aPart.text("the result")));
  }

  private static List<A2aTaskUpdate> updates() {
    var halfDone =
        new A2aTask.Status(A2aTask.State.WORKING, List.of(A2aPart.text("half done")), HALF_DONE_AT);
    return List.of(
        A2aTaskUpdate.status(halfDone),
        A2aTaskUpdate.artifact(resultArtifact()),
        A2aTaskUpdate.status(completedStatus()));
  }

  private static String encode(String json) {
    return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
  }

  private static void assertA2aError(Runnable call, int httpStatus, OptionalInt errorCode) {
    var error = catchThrowableOfType(A2aClientException.class, call::run);
    assertThat(error).isNotNull();
    assertThat(error.httpStatus()).isEqualTo(httpStatus);
    assertThat(error.errorCode()).isEqualTo(errorCode);
  }
}
