/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.grpc

import java.util.Locale

import akka.runtime.sdk.spi.SpiRemoteClientAuth
import com.typesafe.config.ConfigFactory
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class RemoteGrpcSettingsSpec extends AnyWordSpec with Matchers {

  private def servers(config: String, testMode: Boolean = false) =
    RemoteGrpcSettings.fromConfig(ConfigFactory.parseString(s"akka.javasdk.grpc-client.servers { $config }"), testMode)

  private def invalid(config: String): String =
    intercept[IllegalArgumentException](servers(config)).getMessage

  "RemoteGrpcSettings" should {

    "have no servers in the reference configuration" in {
      RemoteGrpcSettings.fromConfig(ConfigFactory.load()) shouldBe empty
    }

    "read a server with a host only, with TLS on port 443" in {
      val claims = servers("""claims { host = "grpc.example.com" }""")("claims")
      claims.host shouldBe "grpc.example.com"
      claims.port shouldBe 443
      claims.useTls shouldBe true
      claims.auth shouldBe SpiRemoteClientAuth.NoAuth
    }

    "read the port, the TLS setting and the auth types" in {
      val all = servers("""
        local { host = "127.0.0.1", port = 9000, use-tls = false }
        bearer { host = "a.example.com", auth { type = bearer, token = "t" } }
        header { host = "b.example.com", auth { type = header, header-name = "X-Api-Key", header-value = "k" } }
        identity { host = "c.example.com", port = 8443, auth { type = workload-identity } }
        """)
      all("local").port shouldBe 9000
      all("local").useTls shouldBe false
      all("bearer").auth shouldBe new SpiRemoteClientAuth.Bearer("t")
      all("header").auth shouldBe new SpiRemoteClientAuth.Header("X-Api-Key", "k")
      all("identity").auth shouldBe SpiRemoteClientAuth.WorkloadIdentity
      all("identity").port shouldBe 8443
    }

    "skip a server without a host" in {
      servers("""claims { auth { type = bearer, token = "t" } }""") shouldBe empty
    }

    "reject credentials for a server without TLS" in {
      val message =
        invalid("""claims { host = "grpc.example.com", use-tls = false, auth { type = workload-identity } }""")
      message should include("remote gRPC server [claims]")
      message should include("akka.javasdk.grpc-client.servers.claims.use-tls")
      message should include("only go over TLS")
    }

    "reject a host that is a URL or has a port" in {
      Seq("https://grpc.example.com", "grpc.example.com:443", "grpc.example.com/path", "").foreach { host =>
        invalid(s"""claims { host = "$host" }""") should include(
          "[akka.javasdk.grpc-client.servers.claims.host] must be a host name or an IPv4 address")
      }
    }

    "reject a port out of range" in {
      Seq(0, 65536).foreach { port =>
        invalid(s"""claims { host = "grpc.example.com", port = $port }""") should include(
          "akka.javasdk.grpc-client.servers.claims.port")
      }
    }

    "reject a header name that gRPC does not accept for a text header" in {
      Seq("x api key", "x-key-bin").foreach { headerName =>
        invalid(s"""
          claims {
            host = "grpc.example.com"
            auth { type = header, header-name = "$headerName", header-value = "k" }
          }""") should include("akka.javasdk.grpc-client.servers.claims.auth.header-name")
      }
    }

    "accept a header name in upper case with any default locale" in {
      val default = Locale.getDefault
      // in Turkish, the lower case of I is a dotless i, which is not a character of a header name
      Locale.setDefault(Locale.forLanguageTag("tr-TR"))
      try servers("""claims {
          host = "grpc.example.com"
          auth { type = header, header-name = "X-API-KEY", header-value = "k" }
        }""")("claims").auth shouldBe new SpiRemoteClientAuth.Header("X-API-KEY", "k")
      finally Locale.setDefault(default)
    }

    "in a test, read a server without a credential value as a server without credentials" in {
      val config = """claims { host = "grpc.example.com", auth { type = bearer } }"""
      invalid(config) should include("akka.javasdk.grpc-client.servers.claims.auth.token")
      servers(config, testMode = true)("claims").auth shouldBe SpiRemoteClientAuth.NoAuth
    }

    "in a test, reject a server without TLS that sets an auth type, also without a credential value" in {
      val config = """claims { host = "grpc.example.com", use-tls = false, auth { type = bearer } }"""
      val message = intercept[IllegalArgumentException](servers(config, testMode = true)).getMessage
      message should include("akka.javasdk.grpc-client.servers.claims.use-tls")
      message should include("only go over TLS")
    }

    "in a test, reject a header name that gRPC does not accept, also without a header value" in {
      Seq("x api key", "x-key-bin").foreach { headerName =>
        val config = s"""claims { host = "grpc.example.com", auth { type = header, header-name = "$headerName" } }"""
        intercept[IllegalArgumentException](servers(config, testMode = true)).getMessage should include(
          "akka.javasdk.grpc-client.servers.claims.auth.header-name")
      }
    }

    "in a test, accept a server without TLS and with the auth type none" in {
      val config = """claims { host = "127.0.0.1", use-tls = false, auth { type = none } }"""
      servers(config, testMode = true)("claims").auth shouldBe SpiRemoteClientAuth.NoAuth
    }
  }
}
