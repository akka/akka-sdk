/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit.impl

import java.util.Locale
import java.util.concurrent.CompletionStage

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.util.control.NonFatal

import akka.annotation.InternalApi
import akka.javasdk.JsonSupport
import akka.javasdk.testkit.MockMcpServer
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpExchange
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 *
 * Serves mocked remote MCP servers on a local port, with the stateless Streamable HTTP transport.
 */
@InternalApi
final class MockedMcpServers private (mocks: Seq[MockMcpServer]) extends LocalMockServer {
  private val log = LoggerFactory.getLogger(classOf[MockedMcpServers])

  private val paths: Seq[(MockMcpServer, String)] =
    mocks.zipWithIndex.map { case (mock, index) =>
      // the path of a server name has one segment before "mcp", so the two cannot clash
      mock -> (if (mock.url.isPresent) s"/by-url/$index/mcp" else s"/${mock.name}/mcp")
    }

  private def localUrl(path: String) = s"http://localhost:$port$path"

  /**
   * Application configuration that points each server name at its mock. It replaces the credentials that the service
   * has for the server, as the mock is plain HTTP and has no use for them.
   */
  val config: Config = {
    def key(m: MockMcpServer, setting: String) = s"akka.javasdk.agent.mcp-client.servers.\"${m.name}\".$setting"
    ConfigFactory.parseMap(
      paths
        .collect {
          case (m, path) if !m.url.isPresent => Seq(key(m, "url") -> localUrl(path), key(m, "auth.type") -> "none")
        }
        .flatten
        .toMap
        .asJava)
  }

  private val urls: Map[String, String] =
    paths.flatMap { case (mock, path) => mock.url.toScala.map(url => lowerCase(url) -> localUrl(path)) }.toMap

  private def lowerCase(url: String) = url.toLowerCase(Locale.ROOT)

  /** The URL of the mock that replaces the given URL, or the given URL when there is no mock for it. */
  def urlFor(url: String): String = urls.getOrElse(lowerCase(url), url)

  override protected def routes: Seq[(String, HttpExchange => Unit)] =
    paths.map { case (mock, path) => path -> ((exchange: HttpExchange) => rpc(exchange, mock)) }

  private def rpc(exchange: HttpExchange, mock: MockMcpServer): Unit =
    if (exchange.getRequestMethod != "POST") exchange.sendResponseHeaders(405, -1)
    else {
      val request = mapper.readTree(exchange.getRequestBody.readAllBytes())
      // a notification has no id and gets no response
      if (!request.has("id")) exchange.sendResponseHeaders(202, -1)
      else {
        val response = mapper.createObjectNode()
        response.put("jsonrpc", "2.0")
        response.set[JsonNode]("id", request.get("id"))
        def error(code: Int, text: String): Unit = {
          val e = response.putObject("error")
          e.put("code", code)
          e.put("message", text)
        }
        val params = request.path("params")
        request.path("method").asText("") match {
          case "initialize" => initialize(response.putObject("result"), mock, params)
          case "tools/list" => listTools(response.putObject("result"), mock)
          case "tools/call" =>
            val toolName = params.path("name").asText("")
            mock.tools.asScala.find(_.name == toolName) match {
              case Some(tool) => callTool(response.putObject("result"), tool, params)
              case None       => error(-32602, s"Mock server [${mock.name}] has no tool [$toolName]")
            }
          case _ => error(-32601, "Method not found")
        }
        reply(exchange, 200, response)
      }
    }

  private def initialize(result: ObjectNode, mock: MockMcpServer, params: JsonNode): Unit = {
    result.put("protocolVersion", params.path("protocolVersion").asText())
    result.putObject("capabilities").putObject("tools").put("listChanged", false)
    val serverInfo = result.putObject("serverInfo")
    serverInfo.put("name", mock.name)
    serverInfo.put("version", "1.0.0")
  }

  private def listTools(result: ObjectNode, mock: MockMcpServer): Unit = {
    val tools = result.putArray("tools")
    mock.tools.asScala.foreach { t =>
      val tool = tools.addObject()
      tool.put("name", t.name)
      tool.put("description", t.description)
      tool.set[JsonNode]("inputSchema", mapper.readTree(t.inputSchema))
    }
  }

  private def resultText(tool: MockMcpServer.Tool, arguments: String): String =
    (tool.handler.apply(arguments): Any) match {
      case null => throw new IllegalStateException(s"The handler of the tool [${tool.name}] returned null")
      case _: CompletionStage[_] | _: java.util.concurrent.Future[_] | _: scala.concurrent.Future[_] =>
        throw new IllegalStateException(
          s"The handler of the tool [${tool.name}] returned a future, return the result itself")
      case text: String => text
      case other        => JsonSupport.encodeToString(other)
    }

  private def callTool(result: ObjectNode, tool: MockMcpServer.Tool, params: JsonNode): Unit = {
    val arguments = Option(params.get("arguments")).getOrElse(mapper.createObjectNode())
    val (text, isError) =
      try (resultText(tool, mapper.writeValueAsString(arguments)), false)
      catch {
        case NonFatal(e) =>
          log.warn("The handler of the tool [{}] of the mock server failed", tool.name, e)
          (Option(e.getMessage).getOrElse(e.toString), true)
      }
    val content = result.putArray("content").addObject()
    content.put("type", "text")
    content.put("text", text)
    result.put("isError", isError)
  }
}

@InternalApi
object MockedMcpServers {
  def start(mocks: java.util.List[MockMcpServer]): MockedMcpServers =
    new MockedMcpServers(mocks.asScala.toSeq).serve()
}
