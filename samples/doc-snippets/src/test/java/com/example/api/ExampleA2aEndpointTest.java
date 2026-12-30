package com.example.api;

import static org.assertj.core.api.Assertions.assertThat;

import akka.javasdk.testkit.TestKit;
import akka.javasdk.testkit.TestKitSupport;
import akka.javasdk.testkit.TestModelProvider;
import com.example.application.WeatherAgent;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

// tag::a2a-client[]
public class ExampleA2aEndpointTest extends TestKitSupport {

  private final TestModelProvider weatherModel = new TestModelProvider();

  @Override
  protected TestKit.Settings testKitSettings() {
    return TestKit.Settings.DEFAULT.withModelProvider(WeatherAgent.class, weatherModel);
  }

  @Test
  public void answersAboutTheWeather() {
    weatherModel.fixedResponse("Sunny in Stockholm");
    var a2a = testKit
      .getA2aEndpointClient(ExampleA2aEndpoint.class) // <1>
      .withHeader("Authorization", bearerToken("alice")); // <2>

    var reply = a2a.sendMessage("What is the weather in Stockholm?"); // <3>

    assertThat(reply.text()).isEqualTo("Sunny in Stockholm"); // <4>
  }

  private static String bearerToken(String subject) {
    var encoder = Base64.getEncoder();
    var header = "{\"alg\":\"none\"}";
    var claims = "{\"iss\":\"my-issuer\",\"sub\":\"" + subject + "\"}";
    return (
      "Bearer " +
      encoder.encodeToString(header.getBytes(StandardCharsets.UTF_8)) +
      "." +
      encoder.encodeToString(claims.getBytes(StandardCharsets.UTF_8))
    );
  }
}
// end::a2a-client[]
