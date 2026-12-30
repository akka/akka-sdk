/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit.impl

import java.util
import java.util.Base64
import java.util.Optional
import java.util.OptionalInt

import scala.collection.immutable.VectorMap
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import akka.annotation.InternalApi
import akka.http.javadsl.model.ContentTypes
import akka.javasdk.JsonSupport
import akka.javasdk.annotations.mcp.ToolAnnotation
import akka.javasdk.http.HttpClient
import akka.javasdk.testkit.McpClientException
import akka.javasdk.testkit.McpEndpointClient
import akka.javasdk.testkit.McpEndpointClient._
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * INTERNAL API Used by the testkit
 */
@InternalApi
private[testkit] object McpEndpointClientImpl {
  private val ProtocolVersion = "2025-11-25"
  private val ProtocolVersionHeader = "MCP-Protocol-Version"

  def apply(httpClient: HttpClient, path: String): McpEndpointClientImpl =
    new McpEndpointClientImpl(httpClient, path, VectorMap.empty)
}

/**
 * INTERNAL API
 */
@InternalApi
private[testkit] final class McpEndpointClientImpl private (
    httpClient: HttpClient,
    path: String,
    // by lower case name, with the name as given and the value
    headers: VectorMap[String, (String, String)])
    extends McpEndpointClient {
  import McpEndpointClientImpl._

  private def mapper = JsonSupport.getObjectMapper

  override def withHeader(name: String, value: String): McpEndpointClient =
    new McpEndpointClientImpl(httpClient, path, headers.updated(name.toLowerCase(util.Locale.ROOT), name -> value))

  override def serverInfo(): ServerInfo = {
    val params = mapper.createObjectNode().put("protocolVersion", ProtocolVersion)
    params.putObject("capabilities")
    params.putObject("clientInfo").put("name", "akka-testkit").put("version", "1")
    val result = request("initialize", params)
    val server = result.path("serverInfo")
    new ServerInfo(
      server.path("name").asText(),
      server.path("version").asText(),
      optionalText(result, "instructions").filter(!_.isEmpty))
  }

  override def listTools(): util.List[Tool] =
    list("tools/list", "tools") { tool =>
      new Tool(
        tool.path("name").asText(),
        tool.path("description").asText(),
        tool.path("inputSchema").toString,
        Option(tool.get("outputSchema")).filterNot(_.isNull).map(_.toString).toJava,
        toolAnnotations(tool.path("annotations")))
    }

  override def callTool(name: String): ToolResult =
    callTool(name, util.Map.of[String, AnyRef]())

  override def callTool(name: String, arguments: util.Map[String, _]): ToolResult = {
    val params = mapper.createObjectNode().put("name", name)
    params.set[JsonNode]("arguments", mapper.valueToTree[JsonNode](arguments))
    val result = request("tools/call", params)
    new ToolResult(result.path("content").path(0).path("text").asText(), result.path("isError").asBoolean())
  }

  override def listResources(): util.List[Resource] =
    list("resources/list", "resources") { resource =>
      new Resource(
        resource.path("uri").asText(),
        resource.path("name").asText(),
        optionalText(resource, "description"),
        optionalText(resource, "mimeType"))
    }

  override def listResourceTemplates(): util.List[ResourceTemplate] =
    list("resources/templates/list", "resourceTemplates") { template =>
      new ResourceTemplate(
        template.path("uriTemplate").asText(),
        template.path("name").asText(),
        optionalText(template, "description"),
        optionalText(template, "mimeType"))
    }

  override def readResource(uri: String): ResourceContents = {
    val contents = request("resources/read", mapper.createObjectNode().put("uri", uri)).path("contents").path(0)
    new ResourceContents(
      contents.path("uri").asText(),
      optionalText(contents, "mimeType"),
      optionalText(contents, "text"),
      // the runtime encodes with line separators allowed by MIME
      optionalText(contents, "blob").map(blob => Base64.getMimeDecoder.decode(blob)))
  }

  override def listPrompts(): util.List[Prompt] =
    list("prompts/list", "prompts") { prompt =>
      new Prompt(
        prompt.path("name").asText(),
        optionalText(prompt, "description"),
        elements(prompt.path("arguments")) { argument =>
          new Argument(
            argument.path("name").asText(),
            optionalText(argument, "description"),
            argument.path("required").asBoolean())
        })
    }

  override def getPrompt(name: String, arguments: util.Map[String, String]): PromptResult = {
    val params = mapper.createObjectNode().put("name", name)
    params.set[JsonNode]("arguments", mapper.valueToTree[JsonNode](arguments))
    new PromptResult(elements(request("prompts/get", params).path("messages")) { message =>
      new Message(message.path("role").asText(), message.path("content").path("text").asText())
    })
  }

  private def list[T](method: String, field: String)(parse: JsonNode => T): util.List[T] =
    elements(request(method, mapper.createObjectNode()).path(field))(parse)

  private def elements[T](array: JsonNode)(parse: JsonNode => T): util.List[T] =
    array.elements().asScala.map(parse).toSeq.asJava

  private def optionalText(node: JsonNode, field: String): Optional[String] =
    Option(node.get(field)).filterNot(_.isNull).map(_.asText()).toJava

  private def toolAnnotations(node: JsonNode): util.Set[ToolAnnotation] = {
    val annotations = util.EnumSet.noneOf(classOf[ToolAnnotation])
    def add(field: String, whenTrue: ToolAnnotation, whenFalse: ToolAnnotation): Unit = {
      val value = node.get(field)
      if (value != null && value.isBoolean) annotations.add(if (value.booleanValue()) whenTrue else whenFalse)
    }
    add("destructiveHint", ToolAnnotation.Destructive, ToolAnnotation.NonDestructive)
    add("idempotentHint", ToolAnnotation.Idempotent, ToolAnnotation.NonIdempotent)
    add("openWorldHint", ToolAnnotation.OpenWorld, ToolAnnotation.ClosedWorld)
    add("readOnlyHint", ToolAnnotation.ReadOnly, ToolAnnotation.Mutating)
    util.Collections.unmodifiableSet(annotations)
  }

  private def request(method: String, params: ObjectNode): JsonNode = {
    val body = mapper.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", method)
    body.set[JsonNode]("params", params)

    val allHeaders =
      if (headers.contains(ProtocolVersionHeader.toLowerCase(util.Locale.ROOT))) headers.values
      else headers.values ++ Seq(ProtocolVersionHeader -> ProtocolVersion)
    val response = allHeaders
      .foldLeft(httpClient.POST(path)) { case (builder, (name, value)) => builder.addHeader(name, value) }
      .withRequestBody(ContentTypes.APPLICATION_JSON, mapper.writeValueAsBytes(body))
      .invoke()

    val status = response.status().intValue()
    val text = response.body().utf8String
    def failure(reason: String, code: OptionalInt) =
      new McpClientException(s"MCP request [$method] to [$path] failed with $reason", status, code)

    if (response.status().isFailure) throw failure(s"HTTP status $status: $text", OptionalInt.empty())
    val json = mapper.readTree(text)
    val error = json.get("error")
    if (error != null)
      throw failure(
        s"error ${error.path("code").asInt()}: ${error.path("message").asText()}",
        OptionalInt.of(error.path("code").asInt()))
    json.path("result")
  }
}
