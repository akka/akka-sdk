/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl

import java.time.Duration

import scala.concurrent.duration.DurationInt

import akka.runtime.sdk.spi.SpiDeployedEventingSettings
import akka.runtime.sdk.spi.SpiDevObjectStorageS3BucketConfig
import akka.runtime.sdk.spi.SpiDevObjectStorageS3PathAccessStyle
import akka.runtime.sdk.spi.SpiDevObjectStorageS3VirtualHostAccessStyle
import akka.runtime.sdk.spi.SpiRemoteClientAuth
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.scalatest.OptionValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class SpiSettingsSpec extends AnyWordSpec with Matchers with OptionValues {

  private def devS3Bucket(extraSettings: String): SpiDevObjectStorageS3BucketConfig = {
    val config: Config = ConfigFactory
      .parseString(s"""
        akka.javasdk.dev-mode.enabled = true
        akka.javasdk.dev-mode.object-storage.buckets = [{
          name = "datasets", provider = "s3", bucket = "datasets", region = "us-east-1"
          credentials { type = "static", access-key-id = "AKID", secret-access-key = "secret" }
          $extraSettings
        }]
      """)
      .withFallback(ConfigFactory.load())
    val buckets = SdkRunner.extractSpiSettings(config).devMode.value.objectStorageBuckets
    buckets should have size 1
    buckets.head.asInstanceOf[SpiDevObjectStorageS3BucketConfig]
  }

  // (toolCallIntent, guardrailAllow, sanitizerNoMasking)
  private def ledgerRecords(settings: String): (Boolean, Boolean, Boolean) = {
    val records = SdkRunner
      .extractSpiSettings(ConfigFactory.parseString(settings).withFallback(ConfigFactory.load()))
      .ledgerSettings
    (records.toolCallIntent, records.guardrailAllow, records.sanitizerNoMasking)
  }

  "The SDK settings" should {
    "pass the remote A2A agents of the service on to the runtime, with a token from the environment" in {
      // `${?A2A_TEST_TOKEN}` is the form the docs use, it takes a system property here in place of an env var
      System.setProperty("A2A_TEST_TOKEN", "from-the-environment")
      try {
        ConfigFactory.invalidateCaches()
        val config = ConfigFactory
          .parseString("""
            akka.javasdk.agent.a2a-client.agents {
              claims {
                card-url = "https://claims.example.com/card"
                auth { type = Bearer, token = ${?A2A_TEST_TOKEN} }
                allowed-hosts = ["rpc.example.com", "other.example.com:8443"]
                request-timeout = 7s
              }
              keyed {
                card-url = "https://keyed.example.com/card"
                auth { type = header, header-name = "x-api-key", header-value = "k" }
              }
              "odd.name".card-url = "http://localhost:1/card"
            }
            """)
          .withFallback(ConfigFactory.load())
          .resolve()
        val agents = SdkRunner.extractSpiSettings(config).a2aAgentSettings
        agents.keySet shouldBe Set("claims", "keyed", "odd.name")

        val claims = agents("claims")
        claims.cardUrl shouldBe "https://claims.example.com/card"
        claims.auth shouldBe new SpiRemoteClientAuth.Bearer("from-the-environment")
        claims.allowedHosts shouldBe Set("rpc.example.com", "other.example.com:8443")
        claims.requestTimeout shouldBe Some(7.seconds)

        agents("keyed").auth shouldBe new SpiRemoteClientAuth.Header("x-api-key", "k")
        agents("keyed").requestTimeout shouldBe None
        agents("odd.name").auth shouldBe SpiRemoteClientAuth.NoAuth
      } finally {
        System.clearProperty("A2A_TEST_TOKEN")
        ConfigFactory.invalidateCaches()
      }
    }

    "read the workload identity auth of a remote A2A agent" in {
      val config = ConfigFactory
        .parseString("""
          akka.javasdk.agent.a2a-client.agents.claims {
            card-url = "https://claims.example.com/card"
            auth { type = workload-identity }
          }
          """)
        .withFallback(ConfigFactory.load())
        .resolve()
      SdkRunner.extractSpiSettings(config).a2aAgentSettings("claims").auth shouldBe
      SpiRemoteClientAuth.WorkloadIdentity
    }

    "name the auth types in the error for an auth type that it does not know" in {
      val config = ConfigFactory
        .parseString("""
          akka.javasdk.agent.a2a-client.agents.claims {
            card-url = "https://claims.example.com/card"
            auth { type = basic }
          }
          """)
        .withFallback(ConfigFactory.load())
        .resolve()
      val message = intercept[IllegalArgumentException](SdkRunner.extractSpiSettings(config)).getMessage
      message should include("akka.javasdk.agent.a2a-client.agents.claims.auth.type")
      message should include(
        "expected none, bearer, header, workload-identity, oauth-client-assertion or oauth-token-exchange")
    }

    "have no remote A2A agents by default" in {
      SdkRunner.extractSpiSettings(ConfigFactory.load()).a2aAgentSettings shouldBe empty
    }

    "treat a remote A2A agent without card-url as not configured" in {
      val config = ConfigFactory
        .parseString("""
          akka.javasdk.agent.a2a-client.agents.claims {
            card-url = ${?A2A_NOT_SET_CARD_URL}
            auth { type = bearer, token = ${?A2A_NOT_SET_TOKEN} }
          }
          """)
        .withFallback(ConfigFactory.load())
        .resolve()
      SdkRunner.extractSpiSettings(config).a2aAgentSettings shouldBe empty
    }

    "fail at start for a remote A2A agent that is not valid, naming the key" in {
      def failure(agent: String): String = {
        val config = ConfigFactory
          .parseString(
            s"akka.javasdk.agent.a2a-client.agents.claims { card-url = \"https://claims.example.com/card\"\n$agent }")
          .withFallback(ConfigFactory.load())
        val e = the[IllegalArgumentException] thrownBy SdkRunner.extractSpiSettings(config)
        e.getMessage
      }

      failure("auth.type = oauth") should (include("[claims]") and include("auth.type") and include("oauth"))
      failure("auth.type = bearer") should (include("[claims]") and include("auth.token"))
      failure("auth { type = header, header-name = x }") should include("auth.header-value")
      failure("auth { type = bearer, token = \"\" }") should include("auth.token")
      failure("allowed-hosts = [\"https://other.example.com/path\"]") should include("allowed-hosts")
      failure("allowed-hosts = [\"*.example.com\"]") should include("allowed-hosts")
      failure("allowed-hosts = [\"rpc.example.com:84a3\"]") should include("allowed-hosts")
      failure("allowed-hosts = [\"rpc.example.com:84430\"]") should include("allowed-hosts")
      failure("allowed-hosts = [\"rpc.example.com:0\"]") should include("allowed-hosts")
      failure("request-timeout = 0s") should include("request-timeout")
      failure("request-timeout = -1s") should include("request-timeout")
    }

    "accept hosts with a port, an underscore or an IPv6 address in allowed-hosts and the card URL" in {
      val config = ConfigFactory
        .parseString("""
          akka.javasdk.agent.a2a-client.agents.claims {
            card-url = "http://claims_agent:9000/card"
            allowed-hosts = ["claims_agent:9000", "rpc.example.com", "[::1]:8443", "rpc.example.com:65535"]
          }
          """)
        .withFallback(ConfigFactory.load())
      val claims = SdkRunner.extractSpiSettings(config).a2aAgentSettings("claims")
      claims.cardUrl shouldBe "http://claims_agent:9000/card"
      claims.allowedHosts shouldBe Set("claims_agent:9000", "rpc.example.com", "[::1]:8443", "rpc.example.com:65535")
    }

    "accept a card URL with an IPv6 address and a port" in {
      val config = ConfigFactory
        .parseString("""akka.javasdk.agent.a2a-client.agents.claims.card-url = "https://[::1]:8443/card"""")
        .withFallback(ConfigFactory.load())
      SdkRunner.extractSpiSettings(config).a2aAgentSettings("claims").cardUrl shouldBe "https://[::1]:8443/card"
    }

    "accept an http card URL without credentials" in {
      val config = ConfigFactory
        .parseString("""akka.javasdk.agent.a2a-client.agents.claims.card-url = "http://localhost:8000/card"""")
        .withFallback(ConfigFactory.load())
      SdkRunner.extractSpiSettings(config).a2aAgentSettings("claims").auth shouldBe SpiRemoteClientAuth.NoAuth
    }

    "fail at start for a remote A2A agent with credentials and a card URL that is not https" in {
      def settings(auth: String) = SdkRunner.extractSpiSettings(
        ConfigFactory
          .parseString(s"""
          akka.javasdk.agent.a2a-client.agents.claims {
            card-url = "http://claims.example.com/card"
            auth $auth
          }""")
          .withFallback(ConfigFactory.load()))

      Seq(
        "{ type = workload-identity }",
        "{ type = bearer, token = SECRET-TOKEN }",
        "{ type = header, header-name = x-api-key, header-value = SECRET-VALUE }").foreach { auth =>
        val e = the[IllegalArgumentException] thrownBy settings(auth)
        e.getMessage should (include("[claims]") and include("auth") and include("card-url") and include("HTTPS"))
        (e.getMessage should not).include("claims.example.com")
        (e.getMessage should not).include("SECRET")
      }
      settings("{ type = none }").a2aAgentSettings("claims").auth shouldBe SpiRemoteClientAuth.NoAuth
    }

    "leave out credentials without a value in a test, and still fail for another mistake" in {
      def settings(auth: String, testMode: Boolean) = SdkRunner.extractSpiSettings(
        ConfigFactory
          .parseString(s"""
          akka.javasdk.agent.a2a-client.agents.claims {
            card-url = "https://claims.example.com/card"
            auth $auth
          }""")
          .withFallback(ConfigFactory.load()),
        testMode)

      Seq("{ type = bearer }", "{ type = header, header-name = x-api-key }").foreach { auth =>
        an[IllegalArgumentException] should be thrownBy settings(auth, testMode = false)
        settings(auth, testMode = true).a2aAgentSettings("claims").auth shouldBe SpiRemoteClientAuth.NoAuth
      }
      settings("{ type = workload-identity }", testMode = true).a2aAgentSettings("claims").auth shouldBe
      SpiRemoteClientAuth.WorkloadIdentity
      settings("{ type = bearer, token = t }", testMode = true).a2aAgentSettings("claims").auth shouldBe
      new SpiRemoteClientAuth.Bearer("t")
      an[IllegalArgumentException] should be thrownBy settings("{ type = oauth }", testMode = true)
      an[IllegalArgumentException] should be thrownBy settings("{ token = t }", testMode = true)
      // the name of a header is not a credential
      (the[IllegalArgumentException] thrownBy settings(
        "{ type = header, header-value = k }",
        testMode = true)).getMessage should include("auth.header-name")
    }

    "fail in a test for a card URL that is not https, also when the credentials have no value" in {
      def settings(auth: String) = SdkRunner.extractSpiSettings(
        ConfigFactory
          .parseString(s"""
          akka.javasdk.agent.a2a-client.agents.claims {
            card-url = "http://claims.example.com/card"
            auth $auth
          }""")
          .withFallback(ConfigFactory.load()),
        testMode = true)

      // a deployment that sets the value fails at start, so the test fails too
      Seq("{ type = bearer }", "{ type = header, header-name = x-api-key }").foreach { auth =>
        (the[IllegalArgumentException] thrownBy settings(auth)).getMessage should
        (include("card-url") and include("HTTPS"))
      }
      settings("{ type = none }").a2aAgentSettings("claims").auth shouldBe SpiRemoteClientAuth.NoAuth
    }

    "pass the remote MCP servers of the service on to the runtime" in {
      val settings = SdkRunner.extractSpiSettings(
        ConfigFactory
          .parseString("""
            akka.javasdk.agent.mcp-client.servers.tools {
              url = "https://tools.example.com/mcp"
              auth { type = workload-identity }
              request-timeout = 7s
            }""")
          .withFallback(ConfigFactory.load()))

      val tools = settings.mcpServerSettings("tools")
      tools.url shouldBe "https://tools.example.com/mcp"
      tools.auth shouldBe SpiRemoteClientAuth.WorkloadIdentity
      tools.requestTimeout shouldBe Some(7.seconds)
    }

    "pass the remote HTTP servers of the service on to the runtime" in {
      val settings = SdkRunner.extractSpiSettings(
        ConfigFactory
          .parseString("""
            akka.javasdk.http-client.servers.api {
              url = "https://api.example.com"
              auth { type = bearer, token = "t" }
            }""")
          .withFallback(ConfigFactory.load()))

      settings.httpServerSettings("api").url shouldBe "https://api.example.com"
      settings.httpServerSettings("api").auth shouldBe new SpiRemoteClientAuth.Bearer("t")
    }

    "pass the remote gRPC servers of the service on to the runtime" in {
      val settings = SdkRunner.extractSpiSettings(
        ConfigFactory
          .parseString("""
            akka.javasdk.grpc-client.servers.claims {
              host = "grpc.example.com"
              auth { type = workload-identity }
            }""")
          .withFallback(ConfigFactory.load()))

      settings.grpcServerSettings("claims").host shouldBe "grpc.example.com"
      settings.grpcServerSettings("claims").useTls shouldBe true
      settings.grpcServerSettings("claims").auth shouldBe SpiRemoteClientAuth.WorkloadIdentity
    }

    "read the auth types that get an access token from a token endpoint" in {
      def auth(block: String, testMode: Boolean = false) = SdkRunner
        .extractSpiSettings(
          ConfigFactory
            .parseString(s"""
              akka.javasdk.agent.a2a-client.agents.claims {
                card-url = "https://claims.example.com/card"
                auth $block
              }""")
            .withFallback(ConfigFactory.load()),
          testMode)
        .a2aAgentSettings("claims")
        .auth
      def invalid(block: String): String = (the[IllegalArgumentException] thrownBy auth(block)).getMessage

      auth("""{
        type = oauth-client-assertion
        token-endpoint = "https://login.example.com/tenant/oauth2/v2.0/token"
        client-id = client-1
        scope = "api://claims/.default"
      }""") shouldBe new SpiRemoteClientAuth.OAuthClientAssertion(
        "https://login.example.com/tenant/oauth2/v2.0/token",
        "client-1",
        Some("api://claims/.default"),
        None)
      auth("""{
        type = oauth-token-exchange
        token-endpoint = "https://sts.example.com/v1/token"
        audience = "//iam.example.com/providers/akka"
        resource = "https://claims.example.com"
      }""") shouldBe new SpiRemoteClientAuth.OAuthTokenExchange(
        "https://sts.example.com/v1/token",
        "//iam.example.com/providers/akka",
        None,
        Some("https://claims.example.com"))
      // both types read both optional values
      auth("""{
        type = oauth-client-assertion
        token-endpoint = "https://login.example.com/tenant/oauth2/v2.0/token"
        client-id = client-1
        scope = "api://claims/.default"
        resource = "https://claims.example.com"
      }""") shouldBe new SpiRemoteClientAuth.OAuthClientAssertion(
        "https://login.example.com/tenant/oauth2/v2.0/token",
        "client-1",
        Some("api://claims/.default"),
        Some("https://claims.example.com"))
      auth("""{
        type = oauth-token-exchange
        token-endpoint = "https://sts.example.com/v1/token"
        audience = "//iam.example.com/providers/akka"
        scope = "https://www.example.com/auth/platform"
        resource = "https://claims.example.com"
      }""") shouldBe new SpiRemoteClientAuth.OAuthTokenExchange(
        "https://sts.example.com/v1/token",
        "//iam.example.com/providers/akka",
        Some("https://www.example.com/auth/platform"),
        Some("https://claims.example.com"))

      invalid("""{ type = oauth-client-assertion, token-endpoint = "https://login.example.com/token" }""") should
      include("auth.client-id")
      invalid("""{ type = oauth-token-exchange, token-endpoint = "https://sts.example.com/token" }""") should
      include("auth.audience")
      invalid("""{ type = oauth-token-exchange, audience = a }""") should include("auth.token-endpoint")

      // the workload identity token only goes to a token endpoint on HTTPS, and the message has no URL
      for {
        url <- Seq("http://login.example.com/SECRET-TENANT/token", "login.example.com/SECRET-TENANT", "/SECRET-TENANT")
        values <- Seq("type = oauth-client-assertion, client-id = c", "type = oauth-token-exchange, audience = a")
      } {
        val message = invalid(s"""{ $values, token-endpoint = "$url" }""")
        message should include("auth.token-endpoint")
        message should include("must be an https URL")
        (message should not).include("SECRET-TENANT")
      }

      // in a test, a value that is not set leaves the credentials out
      Seq(
        """{ type = oauth-client-assertion, token-endpoint = "https://login.example.com/token" }""",
        """{ type = oauth-client-assertion, client-id = c }""",
        """{ type = oauth-token-exchange, token-endpoint = "https://sts.example.com/token" }""",
        """{ type = oauth-token-exchange, audience = a }""").foreach { block =>
        auth(block, testMode = true) shouldBe SpiRemoteClientAuth.NoAuth
      }
      // a token endpoint that is not valid also fails in a test, as it fails in a deployment
      Seq("type = oauth-client-assertion", "type = oauth-token-exchange").foreach { values =>
        (the[IllegalArgumentException] thrownBy auth(
          s"""{ $values, token-endpoint = "http://login.example.com/token" }""",
          testMode = true)).getMessage should include("auth.token-endpoint")
      }
    }

    "not show the card URL when it is not valid" in {
      Seq(
        "ftp://claims.example.com/card?key=SECRET-KEY",
        "https://claims.example.com/card?key=SECRET KEY",
        "/card?key=SECRET-KEY",
        "https://claims.example.com:80a0/card?key=SECRET-KEY",
        "https://:8443/card?key=SECRET-KEY",
        "https://*.example.com/card?key=SECRET-KEY",
        "https://claims.example.com:8443:9/card?key=SECRET-KEY",
        "https://claims.example.com:84430/card?key=SECRET-KEY",
        "https://claims.example.com:/card?key=SECRET-KEY",
        "https://user:SECRET-PW@claims.example.com/card?key=SECRET-KEY",
        "http://claims_agent:90a0/card?key=SECRET-KEY")
        .foreach { url =>
          val config = ConfigFactory
            .parseString(s"""akka.javasdk.agent.a2a-client.agents.claims.card-url = "$url" """)
            .withFallback(ConfigFactory.load())
          val e = the[IllegalArgumentException] thrownBy SdkRunner.extractSpiSettings(config)
          e.getMessage should (include("[claims]") and include("card-url"))
          (e.getMessage should not).include("SECRET")
          (e.getMessage should not).include("example.com")
          (e.getMessage should not).include("claims_agent")
        }
    }

    "fail at start when the card URL has user info, also without auth" in {
      Seq("http://SECRET@claims.example.com/card", "https://SECRET@claims.example.com:8443/card").foreach { url =>
        val config = ConfigFactory
          .parseString(s"""akka.javasdk.agent.a2a-client.agents.claims.card-url = "$url" """)
          .withFallback(ConfigFactory.load())
        val e = the[IllegalArgumentException] thrownBy SdkRunner.extractSpiSettings(config)
        e.getMessage should (include("[claims]") and include("card-url"))
        (e.getMessage should not).include("SECRET")
        (e.getMessage should not).include("example.com")
      }
    }

    "fail at start when a remote A2A agent is not a configuration section" in {
      val config = ConfigFactory
        .parseString("akka.javasdk.agent.a2a-client.agents.claims = 5")
        .withFallback(ConfigFactory.load())
      val e = the[IllegalArgumentException] thrownBy SdkRunner.extractSpiSettings(config)
      e.getMessage shouldBe
      "The remote A2A agent [claims] is not valid: [akka.javasdk.agent.a2a-client.agents.claims] must be a configuration section"
    }

    "parse all valid google pub sub modes" in {
      val modes = Seq(
        "automatic" -> SpiDeployedEventingSettings.Automatic,
        "automatic-subscription" -> SpiDeployedEventingSettings.AutomaticSubscription,
        "manual" -> SpiDeployedEventingSettings.Manual)

      val defaults = ConfigFactory.load()

      modes.map { case (name, mode) =>
        val config =
          ConfigFactory
            .parseString(s"""akka.javasdk.eventing.google-pubsub.mode = $name""")
            .withFallback(defaults)
        val pubSubOverrides = SdkRunner
          .extractSpiSettings(config)
          .eventingSettings
          .get
          .overrides
          .collect { case g: SpiDeployedEventingSettings.GooglePubSubOverrides => g }
        pubSubOverrides should have size 1
        pubSubOverrides.head.mode.get shouldBe mode

      }
    }

    "leave a dev-mode S3 bucket addressing Amazon S3 when no endpoint url is set" in {
      val s3 = devS3Bucket("")
      s3.name shouldBe "datasets"
      s3.region shouldBe "us-east-1"
      s3.endpointUrl shouldBe None
      s3.accessStyle shouldBe None
    }

    "parse an endpoint url on a dev-mode S3 bucket" in {
      val s3 = devS3Bucket("""endpoint-url = "http://localhost:9000"""")
      s3.endpointUrl shouldBe Some("http://localhost:9000")
      // not set here, so the runtime applies path access style because the endpoint url is set
      s3.accessStyle shouldBe None
    }

    "parse an explicit access style on a dev-mode S3 bucket" in {
      val path = devS3Bucket("""
        endpoint-url = "http://localhost:9000"
        access-style = path
      """)
      path.accessStyle shouldBe Some(SpiDevObjectStorageS3PathAccessStyle)

      val virtual = devS3Bucket("""
        endpoint-url = "http://{bucket}.localhost:9000"
        access-style = virtual
      """)
      virtual.accessStyle shouldBe Some(SpiDevObjectStorageS3VirtualHostAccessStyle)
    }

    "fail on an unknown access style for a dev-mode S3 bucket" in {
      val ex = intercept[IllegalArgumentException] {
        devS3Bucket("""access-style = sideways""")
      }
      ex.getMessage should include("Unknown S3 access style")
      ex.getMessage should include("sideways")
      ex.getMessage should include("datasets")
    }

    "use 7 days for cleanup of deleted entities by default" in {
      SdkRunner.extractSpiSettings(ConfigFactory.load()).cleanupDeletedEntityAfter shouldBe Duration.ofDays(7)
    }

    "use the configured cleanup of deleted entities" in {
      val config = ConfigFactory
        .parseString("akka.javasdk.entity.cleanup-deleted-after = 3 days")
        .withFallback(ConfigFactory.load())
      SdkRunner.extractSpiSettings(config).cleanupDeletedEntityAfter shouldBe Duration.ofDays(3)
    }

    "fail on the unsupported event-sourced-entity.cleanup-deleted-after setting" in {
      val config = ConfigFactory
        .parseString("akka.javasdk.event-sourced-entity.cleanup-deleted-after = 3 days")
        .withFallback(ConfigFactory.load())
      val ex = intercept[IllegalArgumentException] {
        SdkRunner.extractSpiSettings(config)
      }
      ex.getMessage should include("akka.javasdk.event-sourced-entity.cleanup-deleted-after")
      ex.getMessage should include("akka.javasdk.entity.cleanup-deleted-after")
    }

    "fail on the unsupported event-sourced-entity.cleanup-deleted-after setting when both settings are defined" in {
      val config = ConfigFactory
        .parseString("""
          akka.javasdk.entity.cleanup-deleted-after = 3 days
          akka.javasdk.event-sourced-entity.cleanup-deleted-after = 3 days
        """)
        .withFallback(ConfigFactory.load())
      val ex = intercept[IllegalArgumentException] {
        SdkRunner.extractSpiSettings(config)
      }
      ex.getMessage should include("akka.javasdk.event-sourced-entity.cleanup-deleted-after")
      ex.getMessage should include("akka.javasdk.entity.cleanup-deleted-after")
    }

    "enable the ledger by default" in {
      SdkRunner.extractSpiSettings(ConfigFactory.load()).ledgerSettings.enabled shouldBe true
    }

    "disable the ledger with ledger.enabled = false" in {
      val config = ConfigFactory
        .parseString("akka.javasdk.agent.ledger.enabled = false")
        .withFallback(ConfigFactory.load())
      SdkRunner.extractSpiSettings(config).ledgerSettings.enabled shouldBe false
    }

    "keep every optional ledger record by default" in {
      ledgerRecords("") shouldBe ((true, true, true))
    }

    "turn off only the tool call intent record" in {
      ledgerRecords("akka.javasdk.agent.ledger.records.tool-call-intent = false") shouldBe ((false, true, true))
    }

    "turn off only the guardrail allow record" in {
      ledgerRecords("akka.javasdk.agent.ledger.records.guardrail-allow = false") shouldBe ((true, false, true))
    }

    "turn off only the sanitizer no masking record" in {
      ledgerRecords("akka.javasdk.agent.ledger.records.sanitizer-no-masking = false") shouldBe ((true, true, false))
    }

    "apply the optional ledger records in dev mode, where the ledger is always enabled" in {
      val config = ConfigFactory
        .parseString("""
          akka.javasdk.dev-mode.enabled = true
          akka.javasdk.agent.ledger.enabled = false
          akka.javasdk.agent.ledger.records.guardrail-allow = false
        """)
        .withFallback(ConfigFactory.load())
      val settings = SdkRunner.extractSpiSettings(config)
      settings.ledgerSettings.enabled shouldBe true
      settings.ledgerSettings.guardrailAllow shouldBe false
      settings.ledgerSettings.toolCallIntent shouldBe true
      settings.ledgerSettings.sanitizerNoMasking shouldBe true
    }
  }

}
