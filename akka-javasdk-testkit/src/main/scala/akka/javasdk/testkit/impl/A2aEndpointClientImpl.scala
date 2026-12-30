/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit.impl

import java.time.Instant
import java.util
import java.util.Optional
import java.util.OptionalInt
import java.util.UUID

import scala.collection.immutable.VectorMap
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import akka.annotation.InternalApi
import akka.http.javadsl.model.ContentTypes
import akka.javasdk.JsonSupport
import akka.javasdk.a2a.A2aAgentMessage
import akka.javasdk.a2a.A2aPart
import akka.javasdk.a2a.A2aResponse
import akka.javasdk.a2a.A2aTask
import akka.javasdk.a2a.A2aTaskUpdate
import akka.javasdk.http.HttpClient
import akka.javasdk.http.StrictResponse
import akka.javasdk.testkit.A2aClientException
import akka.javasdk.testkit.A2aEndpointClient
import akka.javasdk.testkit.A2aEndpointClient._
import akka.util.ByteString
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * INTERNAL API Used by the testkit
 */
@InternalApi
private[testkit] object A2aEndpointClientImpl {
  private val ProtocolVersion = "1.0"
  private val ProtocolVersionHeader = "A2A-Version"
  private val CardPath = "/.well-known/agent-card.json"

  def apply(httpClient: HttpClient, endpointPath: String): A2aEndpointClientImpl = {
    // the runtime serves the endpoint without a trailing slash
    val trimmed = endpointPath.trim.stripSuffix("/")
    val prefix = if (trimmed.isEmpty || trimmed.startsWith("/")) trimmed else "/" + trimmed
    new A2aEndpointClientImpl(httpClient, prefix, VectorMap.empty)
  }
}

/**
 * INTERNAL API
 */
@InternalApi
private[testkit] final class A2aEndpointClientImpl private (
    httpClient: HttpClient,
    prefix: String,
    // by lower case name, with the name as given and the value
    headers: VectorMap[String, (String, String)])
    extends A2aEndpointClient {
  import A2aEndpointClientImpl._

  private def mapper = JsonSupport.getObjectMapper

  private val path = if (prefix.isEmpty) "/" else prefix

  override def withHeader(name: String, value: String): A2aEndpointClient =
    new A2aEndpointClientImpl(httpClient, prefix, headers.updated(name.toLowerCase(util.Locale.ROOT), name -> value))

  override def agentCard(): AgentCard = {
    val cardPath = prefix + CardPath
    val response = headers.values
      .foldLeft(httpClient.GET(cardPath)) { case (builder, (name, value)) => builder.addHeader(name, value) }
      .invoke()
    val card = successBody(response, s"A2A request for the Agent Card at [$cardPath]")
    val provider =
      Option(card.get("provider")).map(p => new Provider(p.path("organization").asText(), p.path("url").asText()))
    new AgentCard(
      card.path("name").asText(),
      card.path("description").asText(),
      card.path("version").asText(),
      provider.toJava,
      card.path("supportedInterfaces").path(0).path("url").asText(),
      card.path("capabilities").path("streaming").asBoolean(),
      elements(card.path("skills")) { skill =>
        new Skill(
          skill.path("id").asText(),
          skill.path("name").asText(),
          skill.path("description").asText(),
          elements(skill.path("tags"))(_.asText()),
          elements(skill.path("examples"))(_.asText()))
      })
  }

  override def sendMessage(text: String): Reply =
    sendMessage(Message.text(text))

  override def sendMessage(message: Message): Reply =
    reply(request("SendMessage", messageParams(message)), util.List.of[A2aTaskUpdate]())

  override def sendStreamingMessage(text: String): Reply =
    sendStreamingMessage(Message.text(text))

  override def sendStreamingMessage(message: Message): Reply =
    stream("SendStreamingMessage", messageParams(message))

  override def getTask(taskId: String): A2aTask =
    parseTask(request("GetTask", taskParams(taskId)))

  override def cancelTask(taskId: String): A2aTask =
    parseTask(request("CancelTask", taskParams(taskId)))

  override def subscribeToTask(taskId: String): Reply =
    stream("SubscribeToTask", taskParams(taskId))

  private def taskParams(taskId: String): ObjectNode =
    mapper.createObjectNode().put("id", taskId)

  private def messageParams(message: Message): ObjectNode = {
    val params = mapper.createObjectNode()
    val json = params.putObject("message")
    json.put("messageId", UUID.randomUUID().toString).put("role", "ROLE_USER")
    val parts = json.putArray("parts")
    message.parts().forEach(part => parts.add(partJson(part)))
    message.contextId().ifPresent(id => json.put("contextId", id))
    message.taskId().ifPresent(id => json.put("taskId", id))
    putMetadata(json, message.metadata())
    params
  }

  private def partJson(part: A2aPart): ObjectNode = {
    val json = mapper.createObjectNode()
    part.content() match {
      case text: A2aPart.Content.Text => json.put("text", text.text())
      case data: A2aPart.Content.Data => json.set[JsonNode]("data", mapper.valueToTree[JsonNode](data.value()))
      case url: A2aPart.Content.Url   => json.put("url", url.url())
      case raw: A2aPart.Content.Raw   => json.put("raw", raw.base64())
      case _: A2aPart.Content.Unknown =>
        throw new IllegalArgumentException("A2aPart.Content.Unknown cannot be sent")
    }
    part.mediaType().ifPresent(mediaType => json.put("mediaType", mediaType))
    part.filename().ifPresent(filename => json.put("filename", filename))
    putMetadata(json, part.metadata())
    json
  }

  private def putMetadata(json: ObjectNode, metadata: util.Map[String, AnyRef]): Unit =
    if (!metadata.isEmpty) json.set[JsonNode]("metadata", mapper.valueToTree[JsonNode](metadata))

  /** A result with a `message` or a `task` field. */
  private def reply(result: JsonNode, updates: util.List[A2aTaskUpdate]): Reply = {
    val (contextId, response): (String, A2aResponse) =
      if (result.has("task")) {
        val task = parseTask(result.get("task"))
        task.contextId() -> task
      } else {
        val message = result.path("message")
        message.path("contextId").asText() ->
        new A2aAgentMessage(elements(message.path("parts"))(parsePart), metadata(message))
      }
    new Reply(contextId, response, updates)
  }

  private def parseTask(task: JsonNode): A2aTask =
    new A2aTask(
      task.path("id").asText(),
      task.path("contextId").asText(),
      parseStatus(task.path("status")),
      elements(task.path("artifacts"))(parseArtifact),
      metadata(task))

  private def parseStatus(status: JsonNode): A2aTask.Status =
    new A2aTask.Status(
      A2aTask.State.valueOf(status.path("state").asText().stripPrefix("TASK_STATE_")),
      elements(status.path("message").path("parts"))(parsePart),
      Instant.parse(status.path("timestamp").asText()))

  private def parseArtifact(artifact: JsonNode): A2aTask.Artifact =
    new A2aTask.Artifact(
      artifact.path("artifactId").asText(),
      optionalText(artifact, "name"),
      elements(artifact.path("parts"))(parsePart))

  private def parsePart(part: JsonNode): A2aPart = {
    val content: A2aPart.Content =
      if (part.has("text")) new A2aPart.Content.Text(part.get("text").asText())
      else if (part.has("data")) new A2aPart.Content.Data(mapper.treeToValue(part.get("data"), classOf[AnyRef]))
      else if (part.has("url")) new A2aPart.Content.Url(part.get("url").asText())
      else if (part.has("raw")) new A2aPart.Content.Raw(part.get("raw").asText())
      else new A2aPart.Content.Unknown(part.fieldNames().asScala.mkString(","))
    new A2aPart(content, optionalText(part, "mediaType"), optionalText(part, "filename"), metadata(part))
  }

  private def parseUpdate(event: JsonNode): A2aTaskUpdate =
    if (event.has("statusUpdate")) {
      val update = event.get("statusUpdate")
      new A2aTaskUpdate.StatusUpdate(parseStatus(update.path("status")), metadata(update))
    } else if (event.has("artifactUpdate")) {
      val update = event.get("artifactUpdate")
      new A2aTaskUpdate.ArtifactUpdate(
        parseArtifact(update.path("artifact")),
        update.path("append").asBoolean(),
        update.path("lastChunk").asBoolean(),
        metadata(update))
    } else throw new IllegalStateException(s"Unexpected event in an A2A stream: $event")

  private def metadata(node: JsonNode): util.Map[String, AnyRef] =
    Option(node.get("metadata")) match {
      case Some(metadata) => mapper.convertValue(metadata, classOf[util.Map[String, AnyRef]])
      case None           => util.Map.of[String, AnyRef]()
    }

  private def elements[T](array: JsonNode)(parse: JsonNode => T): util.List[T] =
    array.elements().asScala.map(parse).toSeq.asJava

  private def optionalText(node: JsonNode, field: String): Optional[String] =
    Option(node.get(field)).filterNot(_.isNull).map(_.asText()).toJava

  private def request(method: String, params: ObjectNode): JsonNode = {
    val what = requestDescription(method)
    val response = post(method, params)
    result(successBody(response, what), response, what)
  }

  /** The events of the stream, after it closed. A request that fails can also get a plain JSON response. */
  private def stream(method: String, params: ObjectNode): Reply = {
    val what = requestDescription(method)
    val response = post(method, params)
    checkStatus(response, what)
    val body = response.body().utf8String
    val responses =
      if (body.startsWith("{")) Seq(body)
      else body.linesIterator.filter(_.startsWith("data:")).map(_.stripPrefix("data:")).toSeq
    val events = responses.map(json => result(mapper.readTree(json), response, what))
    if (events.isEmpty)
      throw new A2aClientException(s"$what returned no events", response.status().intValue(), OptionalInt.empty())
    reply(events.head, events.tail.map(parseUpdate).asJava)
  }

  private def requestDescription(method: String): String =
    s"A2A request [$method] to [$path]"

  private def post(method: String, params: ObjectNode): StrictResponse[ByteString] = {
    val body = mapper.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", method)
    body.set[JsonNode]("params", params)

    val allHeaders =
      if (headers.contains(ProtocolVersionHeader.toLowerCase(util.Locale.ROOT))) headers.values
      else headers.values ++ Seq(ProtocolVersionHeader -> ProtocolVersion)
    allHeaders
      .foldLeft(httpClient.POST(path)) { case (builder, (name, value)) => builder.addHeader(name, value) }
      .withRequestBody(ContentTypes.APPLICATION_JSON, mapper.writeValueAsBytes(body))
      .invoke()
  }

  private def checkStatus(response: StrictResponse[ByteString], what: String): Unit =
    if (response.status().isFailure) {
      val status = response.status().intValue()
      throw new A2aClientException(
        s"$what failed with HTTP status $status: ${response.body().utf8String}",
        status,
        OptionalInt.empty())
    }

  private def successBody(response: StrictResponse[ByteString], what: String): JsonNode = {
    checkStatus(response, what)
    mapper.readTree(response.body().utf8String)
  }

  private def result(json: JsonNode, response: StrictResponse[ByteString], what: String): JsonNode = {
    val error = json.get("error")
    if (error != null) {
      val code = error.path("code").asInt()
      throw new A2aClientException(
        s"$what failed with error $code: ${error.path("message").asText()}",
        response.status().intValue(),
        OptionalInt.of(code))
    }
    json.path("result")
  }
}
