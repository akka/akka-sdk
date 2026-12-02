/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.http

import akka.runtime.sdk.spi.SpiRemoteClientAuth
import com.typesafe.config.ConfigFactory
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class RemoteHttpSettingsSpec extends AnyWordSpec with Matchers {

  private def servers(config: String) =
    RemoteHttpSettings.fromConfig(ConfigFactory.parseString(s"akka.javasdk.http-client.servers { $config }"))

  private def invalid(config: String): String =
    intercept[IllegalArgumentException](servers(config)).getMessage

  "RemoteHttpSettings" should {

    "have no servers in the reference configuration" in {
      RemoteHttpSettings.fromConfig(ConfigFactory.load()) shouldBe empty
    }

    "read a server with a URL only" in {
      val api = servers("""api { url = "http://localhost:8000" }""")("api")
      api.url shouldBe "http://localhost:8000"
      api.auth shouldBe SpiRemoteClientAuth.NoAuth
    }

    "read the auth types" in {
      val all = servers("""
        bearer { url = "https://a.example.com", auth { type = bearer, token = "t" } }
        header { url = "https://b.example.com", auth { type = header, header-name = "x-api-key", header-value = "k" } }
        identity { url = "https://c.example.com", auth { type = workload-identity } }
        """)
      all("bearer").auth shouldBe new SpiRemoteClientAuth.Bearer("t")
      all("header").auth shouldBe new SpiRemoteClientAuth.Header("x-api-key", "k")
      all("identity").auth shouldBe SpiRemoteClientAuth.WorkloadIdentity
    }

    "skip a server without a URL" in {
      servers("""api { auth { type = bearer, token = "t" } }""") shouldBe empty
    }

    "reject credentials for a URL that is not https, without showing the URL" in {
      val message = invalid("""api { url = "http://api.example.com/SECRET", auth { type = workload-identity } }""")
      message should include("akka.javasdk.http-client.servers.api.url")
      message should include("must be an https URL")
      (message should not).include("SECRET")
    }

    "reject a URL with a query or a fragment, without showing the URL" in {
      Seq("https://api.example.com?key=SECRET", "https://api.example.com/v1#SECRET").foreach { url =>
        val message = invalid(s"""api { url = "$url" }""")
        message should include("akka.javasdk.http-client.servers.api.url")
        message should include("must not have a query or a fragment")
        (message should not).include("SECRET")
      }
    }

    "leave out a bearer token without a value in a test" in {
      val config = ConfigFactory.parseString(
        """akka.javasdk.http-client.servers.api { url = "https://api.example.com", auth { type = bearer } }""")
      an[IllegalArgumentException] should be thrownBy RemoteHttpSettings.fromConfig(config)
      RemoteHttpSettings.fromConfig(config, testMode = true)("api").auth shouldBe SpiRemoteClientAuth.NoAuth
    }

    "reject a URL that is not http or https, and a server that is not a section" in {
      invalid("""api { url = "ftp://api.example.com" }""") should include("must be an http or https URL")
      invalid("""api = "https://api.example.com" """) should include("must be a configuration section")
    }
  }
}
