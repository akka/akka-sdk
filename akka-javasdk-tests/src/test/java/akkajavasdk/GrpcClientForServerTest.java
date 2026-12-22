/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import akka.javasdk.testkit.TestKit;
import akkajavasdk.protocol.TestGrpcServiceClient;
import akkajavasdk.protocol.TestGrpcServiceOuterClass;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/** The gRPC servers of the configuration reach the gRPC client provider of a started service. */
@ExtendWith(Junit5LogCapturing.class)
public class GrpcClientForServerTest {

  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  public void shouldCallAServerOfTheConfiguration() {
    // the server is the gRPC endpoint of another started service
    TestKit server = new TestKit(TestKit.Settings.DEFAULT.withEphemeralPort()).start();
    TestKit testKit = null;
    try {
      String config =
          """
          akka.javasdk.grpc-client.servers.test-grpc {
            host = "localhost"
            port = %d
            use-tls = false
          }
          """
              .formatted(server.getPort());
      testKit =
          new TestKit(TestKit.Settings.DEFAULT.withEphemeralPort().withAdditionalConfig(config))
              .start();
      var provider = testKit.getGrpcClientProvider();

      var request = TestGrpcServiceOuterClass.In.newBuilder().setData("Hello world").build();
      var response =
          provider.grpcClientForServer(TestGrpcServiceClient.class, "test-grpc").simple(request);
      assertThat(response.getData()).isEqualTo("Hello world");

      assertThatThrownBy(
              () -> provider.grpcClientForServer(TestGrpcServiceClient.class, "not-defined"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("[not-defined]");
    } finally {
      if (testKit != null) testKit.stop();
      server.stop();
    }
  }
}
