/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit.impl

import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

import scala.util.control.NonFatal

import akka.annotation.InternalApi
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer

/**
 * INTERNAL API
 *
 * An HTTP server on a local port that serves mocks of remote servers.
 */
@InternalApi
private[impl] abstract class LocalMockServer {
  protected val mapper = new ObjectMapper()
  private val server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
  protected val port: Int = server.getAddress.getPort

  /** The paths of the server, with the handler of each. */
  protected def routes: Seq[(String, HttpExchange => Unit)]

  protected final def serve(): this.type = {
    try {
      routes.foreach { case (path, handler) => server.createContext(path, exchange => handle(exchange, handler)) }
      server.setExecutor(Executors.newCachedThreadPool())
      server.start()
    } catch {
      case NonFatal(e) =>
        stop()
        throw e
    }
    this
  }

  final def stop(): Unit = {
    server.stop(0)
    server.getExecutor match {
      case e: java.util.concurrent.ExecutorService => e.shutdownNow()
      case _                                       =>
    }
  }

  private def handle(exchange: HttpExchange, handler: HttpExchange => Unit): Unit =
    try handler(exchange)
    catch {
      case NonFatal(e) => reply(exchange, 500, mapper.createObjectNode().put("error", String.valueOf(e.getMessage)))
    } finally exchange.close()

  protected final def reply(exchange: HttpExchange, status: Int, body: JsonNode): Unit = {
    val bytes = mapper.writeValueAsString(body).getBytes(StandardCharsets.UTF_8)
    exchange.getResponseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(status, bytes.length.toLong)
    exchange.getResponseBody.write(bytes)
  }
}
