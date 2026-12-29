package com.example.api;

import static org.assertj.core.api.Assertions.assertThat;

import akka.javasdk.testkit.TestKitSupport;
import java.util.Map;
import org.junit.jupiter.api.Test;

// tag::mcp-client[]
public class ExampleMcpEndpointTest extends TestKitSupport {

  @Test
  public void dividesTwoNumbers() {
    var mcp = testKit.getMcpEndpointClient(ExampleMcpEndpoint.class); // <1>

    var result = mcp.callTool("divide", Map.of("dividend", 7, "divisor", 2)); // <2>

    assertThat(result.isError()).isFalse();
    assertThat(result.as(ExampleMcpEndpoint.DivisionResult.class)).isEqualTo( // <3>
      new ExampleMcpEndpoint.DivisionResult(3, 1)
    );
  }

  @Test
  public void reportsDivisionByZero() {
    var mcp = testKit.getMcpEndpointClient(ExampleMcpEndpoint.class);

    var result = mcp.callTool("divide", Map.of("dividend", 7, "divisor", 0));

    assertThat(result.isError()).isTrue(); // <4>
    assertThat(result.text()).contains("The divisor must not be 0");
  }
}
// end::mcp-client[]
