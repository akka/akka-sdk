/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.agent

import scala.concurrent.Await
import scala.concurrent.duration._

import akka.javasdk.agent.RemoteMcpTools
import akka.javasdk.impl.agent.GuardrailProvider.AgentGuardrails
import akka.runtime.sdk.spi.SpiAgent
import com.typesafe.config.ConfigFactory
import io.opentelemetry.api.OpenTelemetry
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

object AgentImplMcpToolsSpec {

  private val InterceptedArguments = """{"echo":"intercepted"}"""

  // Records what each hook receives.
  final class RecordingInterceptor extends RemoteMcpTools.ToolInterceptor {
    @volatile var requestToolName: String = _
    @volatile var requestIsError: Boolean = _
    @volatile var responseToolName: String = _
    @volatile var responseIsError: Boolean = _
    @volatile var responseArguments: String = _

    override def interceptRequest(
        context: RemoteMcpTools.ToolInterceptorContext,
        requestPayloadJson: String): String = {
      requestToolName = context.toolName()
      requestIsError = context.isError()
      InterceptedArguments
    }

    override def interceptResponse(
        context: RemoteMcpTools.ToolInterceptorContext,
        requestPayloadJson: String,
        responsePayload: String): String = {
      responseToolName = context.toolName()
      responseIsError = context.isError()
      responseArguments = requestPayloadJson
      s"intercepted $responsePayload"
    }
  }

  final class ThrowingInterceptor extends RemoteMcpTools.ToolInterceptor {
    override def interceptRequest(context: RemoteMcpTools.ToolInterceptorContext, requestPayloadJson: String): String =
      throw new IllegalStateException("request failed")

    override def interceptResponse(
        context: RemoteMcpTools.ToolInterceptorContext,
        requestPayloadJson: String,
        responsePayload: String): String =
      throw new IllegalStateException("response failed")
  }
}

class AgentImplMcpToolsSpec extends AnyWordSpec with Matchers {
  import AgentImplMcpToolsSpec._

  private val noGuardrails = new AgentGuardrails(Seq.empty, () => OpenTelemetry.noop().getTracer("test"))

  private val request = new SpiAgent.ToolCallRequest("call-1", "echo", """{"echo":"hi"}""")

  private def hooksFor(interceptor: RemoteMcpTools.ToolInterceptor): SpiAgent.McpToolCallHooks = {
    val mcpTools = new RemoteMcpToolsImpl("http://example.com/mcp").withToolInterceptor(interceptor)

    AgentImpl.toSpiMcpEndpoints(Seq(mcpTools), noGuardrails).head.toolInterceptor match {
      case Some(hooks: SpiAgent.McpToolCallHooks) => hooks
      case other                                  => fail(s"expected McpToolCallHooks, got [$other]")
    }
  }

  "AgentImpl.validateMcpServersConfigured" should {
    val config = ConfigFactory.parseString("""
      akka.javasdk.agent.mcp-client.servers {
        tools.url = "https://tools.example.com/mcp"
        "odd.name".url = "https://odd.example.com/mcp"
        nourl.auth.type = none
      }""")

    "accept servers that have a url, also with a dot in the name, and servers by URL" in {
      AgentImpl.validateMcpServersConfigured(
        Seq(
          RemoteMcpTools.named("tools"),
          RemoteMcpTools.named("odd.name"),
          RemoteMcpTools.fromServer("https://other.example.com/mcp")),
        config,
        "my-agent")
    }

    "fail for a server without a url and for a server that is not configured, naming the agent and the key" in {
      Seq("nourl", "unknown").foreach { name =>
        val e = the[IllegalArgumentException] thrownBy AgentImpl.validateMcpServersConfigured(
          Seq(RemoteMcpTools.named("tools"), RemoteMcpTools.named(name)),
          config,
          "my-agent")
        e.getMessage should include("my-agent")
        e.getMessage should include(s"[$name]")
        e.getMessage should include(s"akka.javasdk.agent.mcp-client.servers.$name.url")
      }
    }
  }

  "AgentImpl.toSdkException" should {
    "give the name of a remote MCP server of the configuration in McpToolCallExecutionException" in {
      def converted(reason: SpiAgent.McpToolCallExecutionFailure) =
        AgentImpl
          .toSdkException(new SpiAgent.AgentException("failed", reason, new RuntimeException("cause")))
          .asInstanceOf[akka.javasdk.agent.McpToolCallExecutionException]

      val named =
        converted(new SpiAgent.McpToolCallExecutionFailure("https://tools.example.com", "search", Some("tools")))
      named.getServerName shouldBe java.util.Optional.of("tools")
      named.getEndpoint shouldBe "https://tools.example.com"
      named.getToolName shouldBe "search"

      val byUrl = converted(new SpiAgent.McpToolCallExecutionFailure("https://example.com/mcp", "search"))
      byUrl.getServerName shouldBe java.util.Optional.empty()
      byUrl.getEndpoint shouldBe "https://example.com/mcp"
    }
  }

  "AgentImpl.toSpiMcpEndpoints" should {

    "use http://<service-name>/mcp as the endpoint of RemoteMcpTools.fromService" in {
      val endpoint = AgentImpl.toSpiMcpEndpoints(Seq(RemoteMcpTools.fromService("payments")), noGuardrails).head

      endpoint.address match {
        case url: SpiAgent.McpServerAddress.Url => url.url shouldBe "http://payments/mcp"
        case other                              => fail(s"expected McpServerAddress.Url, got [$other]")
      }
    }

    "use the name of the server as the address of RemoteMcpTools.named" in {
      val endpoint = AgentImpl
        .toSpiMcpEndpoints(
          Seq(RemoteMcpTools.named("tools").withTimeout(java.time.Duration.ofSeconds(5))),
          noGuardrails)
        .head

      endpoint.address match {
        case named: SpiAgent.McpServerAddress.Named => named.name shouldBe "tools"
        case other                                  => fail(s"expected a named address, got [$other]")
      }
      endpoint.toolTimeout shouldBe Some(5.seconds)
    }

    "not accept an empty name in RemoteMcpTools.named" in {
      intercept[IllegalArgumentException](RemoteMcpTools.named(""))
    }

    "pass the client headers, the tool filter and the interceptor of RemoteMcpTools.named" in {
      val header = akka.http.javadsl.model.headers.RawHeader.create("x-team", "claims")
      val endpoint = AgentImpl
        .toSpiMcpEndpoints(
          Seq(
            RemoteMcpTools
              .named("tools")
              .addClientHeader(header)
              .withAllowedToolNames("search")
              .withToolInterceptor(new RecordingInterceptor)),
          noGuardrails)
        .head

      endpoint.additionalClientHeaders.map(h => h.name() -> h.value()) shouldBe Seq("x-team" -> "claims")
      endpoint.toolNameFilter("search") shouldBe true
      endpoint.toolNameFilter("delete") shouldBe false
      endpoint.toolInterceptor.get shouldBe a[SpiAgent.McpToolCallHooks]
    }

    "have equal RemoteMcpTools for the same URL and for the same name" in {
      RemoteMcpTools.fromServer("https://example.com/mcp") shouldBe RemoteMcpTools.fromServer("https://example.com/mcp")
      RemoteMcpTools.named("tools") shouldBe RemoteMcpTools.named("tools")
      RemoteMcpTools.named("tools") should not be RemoteMcpTools.named("other")
      RemoteMcpTools.named("tools") should not be RemoteMcpTools.fromServer("tools")
    }

    "give interceptRequest the tool name and return the arguments it returns" in {
      val interceptor = new RecordingInterceptor
      val hooks = hooksFor(interceptor)

      Await.result(hooks.interceptRequest(request), 3.seconds) shouldBe InterceptedArguments
      interceptor.requestToolName shouldBe "echo"
      interceptor.requestIsError shouldBe false
    }

    "give interceptResponse the arguments that were sent and keep the error flag" in {
      val interceptor = new RecordingInterceptor
      val hooks = hooksFor(interceptor)

      val result = Await.result(
        hooks.interceptResponse(request, InterceptedArguments, new SpiAgent.McpToolCallResult("boom", isError = true)),
        3.seconds)

      result.text shouldBe "intercepted boom"
      result.isError shouldBe true
      interceptor.responseToolName shouldBe "echo"
      interceptor.responseArguments shouldBe InterceptedArguments
      interceptor.responseIsError shouldBe true
    }

    "give interceptResponse a false error flag for a successful result" in {
      val interceptor = new RecordingInterceptor
      val hooks = hooksFor(interceptor)

      val result = Await.result(
        hooks.interceptResponse(request, InterceptedArguments, new SpiAgent.McpToolCallResult("ok", isError = false)),
        3.seconds)

      result.text shouldBe "intercepted ok"
      result.isError shouldBe false
      interceptor.responseIsError shouldBe false
    }

    "keep the arguments and the result when the default interceptor methods leave them unchanged" in {
      val hooks = hooksFor(new RemoteMcpTools.ToolInterceptor {})

      Await.result(hooks.interceptRequest(request), 3.seconds) shouldBe request.arguments
      val result = Await.result(
        hooks.interceptResponse(request, request.arguments, new SpiAgent.McpToolCallResult("failed", isError = true)),
        3.seconds)
      result.text shouldBe "failed"
      result.isError shouldBe true
    }

    "return a failed Future when the interceptor throws" in {
      val hooks = hooksFor(new ThrowingInterceptor)

      val requestResult = hooks.interceptRequest(request)
      val responseResult =
        hooks.interceptResponse(request, InterceptedArguments, new SpiAgent.McpToolCallResult("ok", isError = false))

      Await.result(requestResult.failed, 3.seconds).getMessage shouldBe "request failed"
      Await.result(responseResult.failed, 3.seconds).getMessage shouldBe "response failed"
    }
  }
}
