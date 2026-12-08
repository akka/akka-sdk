/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.agent

import scala.concurrent.duration.DurationInt

import akka.runtime.sdk.spi.SpiRemoteClientAuth
import com.typesafe.config.ConfigFactory
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class RemoteMcpSettingsSpec extends AnyWordSpec with Matchers {

  private def servers(config: String) =
    RemoteMcpSettings.fromConfig(ConfigFactory.parseString(s"akka.javasdk.agent.mcp-client.servers { $config }"))

  private def invalid(config: String): String =
    intercept[IllegalArgumentException](servers(config)).getMessage

  "RemoteMcpSettings" should {

    "have no servers in the reference configuration" in {
      RemoteMcpSettings.fromConfig(ConfigFactory.load()) shouldBe empty
    }

    "read a server with a URL only" in {
      val tools = servers("""tools { url = "http://localhost:8000/mcp" }""")("tools")
      tools.url shouldBe "http://localhost:8000/mcp"
      tools.auth shouldBe SpiRemoteClientAuth.NoAuth
      tools.requestTimeout shouldBe None
    }

    "read the auth types and the timeout" in {
      val all = servers("""
        bearer { url = "https://a.example.com/mcp", auth { type = bearer, token = "t" }, request-timeout = 5s }
        header { url = "https://b.example.com/mcp", auth { type = header, header-name = "x-api-key", header-value = "k" } }
        identity { url = "https://c.example.com/mcp", auth { type = workload-identity } }
        open { url = "https://d.example.com/mcp", auth { type = none } }
        """)
      all("bearer").auth shouldBe new SpiRemoteClientAuth.Bearer("t")
      all("bearer").requestTimeout shouldBe Some(5.seconds)
      all("header").auth shouldBe new SpiRemoteClientAuth.Header("x-api-key", "k")
      all("identity").auth shouldBe SpiRemoteClientAuth.WorkloadIdentity
      all("open").auth shouldBe SpiRemoteClientAuth.NoAuth
    }

    "skip a server without a URL" in {
      servers("""tools { auth { type = bearer, token = "t" } }""") shouldBe empty
    }

    "keep a name with a dot" in {
      servers(""""odd.name" { url = "http://localhost:8000/mcp" }""").keySet shouldBe Set("odd.name")
    }

    "reject a URL that is not http or https, without showing it" in {
      val message = invalid("""tools { url = "ftp://tools.example.com/SECRET" }""")
      message should include("akka.javasdk.agent.mcp-client.servers.tools.url")
      (message should not).include("SECRET")
    }

    "reject credentials for a URL that is not https" in {
      val message =
        invalid("""tools { url = "http://tools.example.com/mcp?key=SECRET", auth { type = workload-identity } }""")
      message should include("is not an https URL")
      (message should not).include("SECRET")
    }

    "reject credentials for the legacy SSE transport" in {
      invalid(
        """tools { url = "https://tools.example.com/sse", auth { type = bearer, token = "t" } }""") should include(
        "legacy SSE")
    }

    "reject an auth type that it does not know, and a bearer without a token" in {
      invalid("""tools { url = "https://tools.example.com/mcp", auth { type = basic } }""") should include(
        "expected none, bearer, header, workload-identity, oauth-client-assertion or oauth-token-exchange")
      invalid("""tools { url = "https://tools.example.com/mcp", auth { type = bearer } }""") should include(
        "akka.javasdk.agent.mcp-client.servers.tools.auth.token")
    }

    "reject a timeout that is not positive, and a server that is not a section" in {
      invalid("""tools { url = "https://tools.example.com/mcp", request-timeout = 0s }""") should include(
        "must be greater than zero")
      invalid("""tools = "https://tools.example.com/mcp" """) should include("must be a configuration section")
    }

    "leave out a bearer token without a value in a test" in {
      val config = ConfigFactory.parseString(
        """akka.javasdk.agent.mcp-client.servers.tools { url = "https://tools.example.com/mcp", auth { type = bearer } }""")
      an[IllegalArgumentException] should be thrownBy RemoteMcpSettings.fromConfig(config)
      RemoteMcpSettings.fromConfig(config, testMode = true)("tools").auth shouldBe SpiRemoteClientAuth.NoAuth
    }
  }
}
